import 'dart:async' show unawaited;
import 'dart:io' show Platform;

import 'package:beecount_ui/beecount_ui.dart';
import 'package:beecount_ui/status_pill.dart';
import 'package:flutter/material.dart';
import 'package:flutter/services.dart';
import 'package:flutter_riverpod/flutter_riverpod.dart';
import 'package:permission_handler/permission_handler.dart';

import '../../l10n/app_localizations.dart';
import '../../pages/automation/ios_auto_billing_page.dart';
import '../../pages/settings/shortcuts_guide_page.dart';
import '../../pages/shared/scaffold/widgets/page_scaffold.dart';
import 'auto_capture_channel.dart';
import 'custom_capture_rule_dialog.dart';

/// Abstracts native auto-capture bridge calls so widget tests stay deterministic.
abstract class AutoCaptureSettingsGateway {
  Future<AutoCapturePermissionsStatus> checkPermissions();
  Future<bool> openPermissionSetting(AutoCapturePermissionKind permission);
  Future<AutoCaptureSettingsState> getSettings();
  Future<bool> updateSettings(AutoCaptureSettingsState settings);
  Future<bool> triggerSimulatedPayment({Locale? locale});
  Future<void> dismissTestOverlay() async {}
}

class _ChannelAutoCaptureSettingsGateway implements AutoCaptureSettingsGateway {
  const _ChannelAutoCaptureSettingsGateway();

  @override
  Future<AutoCapturePermissionsStatus> checkPermissions() async {
    try {
      return await AutoCaptureChannel.checkPermissions();
    } on MissingPluginException {
      return AutoCapturePermissionsStatus.fromMap(null);
    }
  }

  @override
  Future<bool> openPermissionSetting(AutoCapturePermissionKind permission) async {
    if (permission == AutoCapturePermissionKind.sms) {
      try {
        final status = await Permission.sms.request();
        if (status.isPermanentlyDenied) {
          await AutoCaptureChannel.openPermissionSetting(
            AutoCapturePermissionKind.appInfo,
          );
        }
        return status.isGranted;
      } on MissingPluginException {
        return false;
      }
    }
    try {
      return await AutoCaptureChannel.openPermissionSetting(permission);
    } on MissingPluginException {
      return false;
    }
  }

  @override
  Future<AutoCaptureSettingsState> getSettings() async {
    try {
      return await AutoCaptureChannel.getSettings();
    } on MissingPluginException {
      return AutoCaptureSettingsState.defaults();
    }
  }

  @override
  Future<bool> updateSettings(AutoCaptureSettingsState settings) async {
    try {
      return await AutoCaptureChannel.updateSettings(settings);
    } on MissingPluginException {
      return false;
    }
  }

  @override
  Future<bool> triggerSimulatedPayment({Locale? locale}) async {
    try {
      return await AutoCaptureChannel.triggerSimulatedPayment(locale: locale);
    } on MissingPluginException {
      return false;
    }
  }

  @override
  Future<void> dismissTestOverlay() async {
    try {
      await AutoCaptureChannel.dismissTestOverlay();
    } on MissingPluginException {
      // Safe no-op in pure widget tests without native host.
    }
  }
}

final autoCaptureSettingsGatewayProvider = Provider<AutoCaptureSettingsGateway>(
  (ref) => const _ChannelAutoCaptureSettingsGateway(),
);

class AutoCaptureSettingsPage extends ConsumerStatefulWidget {
  const AutoCaptureSettingsPage({super.key, this.isAndroidOverride});

  final bool? isAndroidOverride;

  @override
  ConsumerState<AutoCaptureSettingsPage> createState() =>
      _AutoCaptureSettingsPageState();
}

class _AutoCaptureSettingsPageState
    extends ConsumerState<AutoCaptureSettingsPage> with WidgetsBindingObserver {
  static const String _iosAutoBillingUrlTemplate =
      'beecount://auto-billing?text=';

  AutoCapturePermissionsStatus _permissions =
      AutoCapturePermissionsStatus.fromMap(null);
  AutoCaptureSettingsState _settings = AutoCaptureSettingsState.defaults();
  bool _loading = true;
  bool _saving = false;
  bool _simulating = false;
  Object? _loadError;
  int _loadSeq = 0;
  bool _hasActiveTestSimulation = false;
  AutoCaptureSettingsGateway? _gateway;

  bool get _effectiveIsAndroid => widget.isAndroidOverride ?? !Platform.isIOS;

  @override
  void initState() {
    super.initState();
    WidgetsBinding.instance.addObserver(this);
    _gateway = ref.read(autoCaptureSettingsGatewayProvider);
    if (_effectiveIsAndroid) {
      _loadAll();
    } else {
      _loading = false;
    }
  }

  @override
  void dispose() {
    _dismissTestOverlayIfNeeded();
    WidgetsBinding.instance.removeObserver(this);
    super.dispose();
  }

  @override
  void didChangeAppLifecycleState(AppLifecycleState state) {
    if (!_effectiveIsAndroid) return;
    if (state == AppLifecycleState.paused ||
        state == AppLifecycleState.hidden ||
        state == AppLifecycleState.detached) {
      _dismissTestOverlayIfNeeded();
    } else if (state == AppLifecycleState.resumed && !_loading) {
      _refreshPermissions();
    }
  }

  void _dismissTestOverlayIfNeeded() {
    if (!_effectiveIsAndroid || !_hasActiveTestSimulation) return;
    _hasActiveTestSimulation = false;
    final gateway = _gateway;
    if (gateway != null) {
      unawaited(gateway.dismissTestOverlay());
    }
  }

  Future<void> _loadAll() async {
    final seq = ++_loadSeq;
    setState(() {
      _loading = true;
      _loadError = null;
    });
    try {
      final gateway = ref.read(autoCaptureSettingsGatewayProvider);
      final perms = await gateway.checkPermissions();
      final settings = await gateway.getSettings();
      if (!mounted || seq != _loadSeq) return;
      setState(() {
        _permissions = perms;
        _settings = settings;
        _loading = false;
      });
    } catch (error) {
      if (!mounted || seq != _loadSeq) return;
      setState(() {
        _loadError = error;
        _loading = false;
      });
    }
  }

  Future<void> _refreshPermissions() async {
    final seq = ++_loadSeq;
    try {
      final perms = await ref
          .read(autoCaptureSettingsGatewayProvider)
          .checkPermissions();
      if (!mounted || seq != _loadSeq) return;
      setState(() {
        _permissions = perms;
        _loadError = null;
      });
    } catch (_) {
      // Keep last known permission snapshot on silent resume refresh.
    }
  }

  Future<void> _openPermission(AutoCapturePermissionKind kind) async {
    await ref
        .read(autoCaptureSettingsGatewayProvider)
        .openPermissionSetting(kind);
    if (mounted) await _refreshPermissions();
  }

  Future<void> _applySettings(AutoCaptureSettingsState next) async {
    if (_saving) return;
    final previous = _settings;
    setState(() {
      _settings = next;
      _saving = true;
    });
    try {
      final ok = await ref
          .read(autoCaptureSettingsGatewayProvider)
          .updateSettings(next);
      if (!mounted) return;
      if (!ok) {
        setState(() => _settings = previous);
        showBeeToast(
          context,
          AppLocalizations.of(context).commonError,
          tone: BeeTone.error,
        );
      }
    } catch (_) {
      if (!mounted) return;
      setState(() => _settings = previous);
      showBeeToast(
        context,
        AppLocalizations.of(context).commonError,
        tone: BeeTone.error,
      );
    } finally {
      if (mounted) setState(() => _saving = false);
    }
  }

  Future<void> _openRuleDialog({CustomCaptureRule? existing}) async {
    final saved = await showDialog<CustomCaptureRule>(
      context: context,
      builder: (_) => CustomCaptureRuleDialog(existing: existing),
    );
    if (!mounted || saved == null) return;
    final nextRules = List<CustomCaptureRule>.from(_settings.customRules);
    final idx = nextRules.indexWhere((r) => r.id == saved.id);
    if (idx >= 0) {
      nextRules[idx] = saved;
    } else {
      nextRules.add(saved);
    }
    await _applySettings(_settings.copyWith(customRules: nextRules));
  }

  Future<void> _toggleRuleEnabled(CustomCaptureRule rule, bool enabled) async {
    final nextRules = [
      for (final item in _settings.customRules)
        if (item.id == rule.id) item.copyWith(enabled: enabled) else item,
    ];
    await _applySettings(_settings.copyWith(customRules: nextRules));
  }

  Future<void> _deleteRule(CustomCaptureRule rule) async {
    final nextRules = _settings.customRules
        .where((item) => item.id != rule.id)
        .toList(growable: false);
    await _applySettings(_settings.copyWith(customRules: nextRules));
  }

  Future<void> _simulateTestOverlay() async {
    if (_simulating) return;
    final l = AppLocalizations.of(context);
    final locale = Localizations.maybeLocaleOf(context);
    setState(() => _simulating = true);
    try {
      final gateway = ref.read(autoCaptureSettingsGatewayProvider);
      _gateway = gateway;
      final latestPerms = await gateway.checkPermissions();
      if (!mounted) return;
      setState(() => _permissions = latestPerms);
      if (!latestPerms.overlay) {
        showBeeToast(
          context,
          l.autoCaptureOverlayRequiredToast,
          tone: BeeTone.warning,
        );
        return;
      }

      _hasActiveTestSimulation = true;
      final shown = await gateway.triggerSimulatedPayment(locale: locale);
      if (!mounted) {
        _dismissTestOverlayIfNeeded();
        return;
      }
      if (!shown) {
        _hasActiveTestSimulation = false;
        showBeeToast(
          context,
          l.autoCaptureOverlayRequiredToast,
          tone: BeeTone.warning,
        );
        return;
      }
      showBeeToast(
        context,
        _settings.autoConfirmEnabled
            ? l.autoCaptureSimulateAutoToast
            : l.autoCaptureSimulateManualToast,
        tone: BeeTone.success,
      );
    } catch (_) {
      if (mounted) {
        showBeeToast(context, l.commonError, tone: BeeTone.error);
      }
    } finally {
      if (mounted) setState(() => _simulating = false);
    }
  }

  Future<void> _copyIosTemplate(AppLocalizations l) async {
    await Clipboard.setData(
      const ClipboardData(text: _iosAutoBillingUrlTemplate),
    );
    if (mounted) {
      showBeeToast(context, l.autoCaptureIosLinkCopied, tone: BeeTone.success);
    }
  }
  @override
  Widget build(BuildContext context) {
    final l = AppLocalizations.of(context);
    if (!_effectiveIsAndroid) return _buildIosPlatformPage(context, l);
    return V4PageScaffold(
      body: Column(
        children: [
          BeePageHeader(
            title: l.autoCaptureTitle,
            leading: const BackButton(),
            actions: [
              BeeIconButton(
                key: const ValueKey('auto-capture-refresh'),
                label: l.autoCaptureRefresh,
                icon: const BeeLineIcon('RefreshCw'),
                onPressed: _loading ? null : _loadAll,
              ),
            ],
          ),
          Expanded(
            child: BeePageBody(
              eager: true,
              children: [
                Text(
                  l.autoCaptureSubtitle,
                  style: TextStyle(
                    fontSize: 11,
                    color: Theme.of(context).hintColor,
                  ),
                ),
                if (_loadError != null) _buildErrorCard(context, l),
                if (!_loading && _permissions.sdkInt >= 33)
                  _buildRestrictedCard(context, l),
                BeeSectionLabel(l.autoCaptureSectionPermissions),
                _buildPermissionsCard(context, l),
                BeeSectionLabel(l.autoCaptureSectionControls),
                _buildControlsCard(context, l),
                BeeSectionLabel(l.autoCaptureSectionApps),
                _buildMonitoredAppsCard(context, l),
                BeeSectionLabel(l.autoCaptureSectionCustomRules),
                _buildCustomRulesCard(context, l),
                BeeSectionLabel(l.autoCaptureSectionTest),
                _buildSimulationCard(context, l),
              ],
            ),
          ),
        ],
      ),
    );
  }

  Widget _buildIosPlatformPage(BuildContext context, AppLocalizations l) {
    final primary = Theme.of(context).colorScheme.primary;
    final cards = BeeCardTheme.of(context);
    return V4PageScaffold(
      body: Column(
        children: [
          BeePageHeader(
            title: l.autoCaptureIosEntryTitle,
            leading: const BackButton(),
          ),
          Expanded(
            child: BeePageBody(
              eager: true,
              children: [
                Text(
                  l.autoCaptureIosSubtitle,
                  style: TextStyle(
                    fontSize: 11,
                    color: Theme.of(context).hintColor,
                  ),
                ),
                DecoratedBox(
                  decoration: BoxDecoration(
                    borderRadius: BorderRadius.circular(22),
                    border: Border.all(color: primary.withValues(alpha: 0.45)),
                  ),
                  child: BeeSurface(
                    key: const ValueKey('auto-capture-ios-boundary-card'),
                    child: Row(
                      crossAxisAlignment: CrossAxisAlignment.start,
                      children: [
                        BeeLineIcon('Smartphone', size: 20, color: primary),
                        const SizedBox(width: 10),
                        Expanded(
                          child: Column(
                            crossAxisAlignment: CrossAxisAlignment.start,
                            children: [
                              Text(
                                l.autoCaptureIosBoundaryTitle,
                                style: const TextStyle(
                                  fontSize: 13,
                                  fontWeight: FontWeight.w600,
                                ),
                              ),
                              const SizedBox(height: 4),
                              Text(
                                l.autoCaptureIosBoundaryDesc,
                                style: TextStyle(
                                  fontSize: 12,
                                  height: 1.5,
                                  color: Theme.of(context).hintColor,
                                ),
                              ),
                            ],
                          ),
                        ),
                      ],
                    ),
                  ),
                ),
                BeeSectionLabel(l.autoCaptureIosSectionMethods),
                _groupedSurface(
                  context,
                  [
                    Padding(
                      padding: const EdgeInsets.symmetric(
                        horizontal: 10,
                        vertical: 12,
                      ),
                      child: Column(
                        crossAxisAlignment: CrossAxisAlignment.stretch,
                        children: [
                          Row(
                            crossAxisAlignment: CrossAxisAlignment.start,
                            children: [
                              const Padding(
                                padding: EdgeInsets.only(top: 2),
                                child: BeeLineIcon('MessageSquare', size: 20),
                              ),
                              const SizedBox(width: 12),
                              Expanded(
                                child: Column(
                                  crossAxisAlignment: CrossAxisAlignment.start,
                                  children: [
                                    Text(
                                      l.autoCaptureIosTextAutoTitle,
                                      style: const TextStyle(
                                        fontSize: 14,
                                        fontWeight: FontWeight.w500,
                                      ),
                                    ),
                                    const SizedBox(height: 4),
                                    Text(
                                      l.autoCaptureIosTextAutoDesc,
                                      style: TextStyle(
                                        fontSize: 12,
                                        height: 1.45,
                                        color: Theme.of(context).hintColor,
                                      ),
                                    ),
                                  ],
                                ),
                              ),
                            ],
                          ),
                          const SizedBox(height: 10),
                          Container(
                            padding: const EdgeInsets.symmetric(
                              horizontal: 10,
                              vertical: 8,
                            ),
                            decoration: BoxDecoration(
                              color: cards.soft,
                              borderRadius: BorderRadius.circular(12),
                            ),
                            child: const SelectableText(
                              _iosAutoBillingUrlTemplate,
                              style: TextStyle(
                                fontFamily: 'monospace',
                                fontSize: 12,
                              ),
                            ),
                          ),
                          const SizedBox(height: 10),
                          BeeButton(
                            key: const ValueKey('auto-capture-ios-copy-url'),
                            label: l.autoCaptureIosCopyUrl,
                            kind: BeeButtonKind.secondary,
                            compact: true,
                            onPressed: () => _copyIosTemplate(l),
                          ),
                        ],
                      ),
                    ),
                    BeeMenuRow(
                      key: const ValueKey('auto-capture-ios-open-screenshot'),
                      title: l.autoCaptureIosScreenshotTitle,
                      subtitle: l.autoCaptureIosScreenshotDesc,
                      leading: const BeeLineIcon('ScanLine', size: 20),
                      onTap: () => Navigator.push(
                        context,
                        MaterialPageRoute<void>(
                          builder: (_) => const IOSAutoBillingPage(),
                        ),
                      ),
                    ),
                    BeeMenuRow(
                      key: const ValueKey('auto-capture-ios-open-shortcuts'),
                      title: l.autoCaptureIosUrlGuideTitle,
                      subtitle: l.autoCaptureIosUrlGuideDesc,
                      leading: const BeeLineIcon('Command', size: 20),
                      onTap: () => Navigator.push(
                        context,
                        MaterialPageRoute<void>(
                          builder: (_) => const ShortcutsGuidePage(),
                        ),
                      ),
                    ),
                  ],
                ),
              ],
            ),
          ),
        ],
      ),
    );
  }

  Widget _buildErrorCard(BuildContext context, AppLocalizations l) =>
      BeeSurface(
        child: Column(
          children: [
            BeeStatus(
              label: l.autoCaptureLoadError,
              detail: '$_loadError',
              tone: BeeTone.error,
            ),
            const SizedBox(height: 10),
            TextButton(
              key: const ValueKey('auto-capture-retry'),
              onPressed: _loadAll,
              child: Text(l.helpCenterRetry),
            ),
          ],
        ),
      );

  Widget _buildRestrictedCard(BuildContext context, AppLocalizations l) {
    final primary = Theme.of(context).colorScheme.primary;
    return DecoratedBox(
      decoration: BoxDecoration(
        borderRadius: BorderRadius.circular(22),
        border: Border.all(color: primary.withValues(alpha: 0.45)),
      ),
      child: BeeSurface(
        key: const ValueKey('auto-capture-restricted-banner'),
        child: Row(
          crossAxisAlignment: CrossAxisAlignment.start,
          children: [
            BeeLineIcon('ShieldCheck', size: 20, color: primary),
            const SizedBox(width: 10),
            Expanded(
              child: Column(
                crossAxisAlignment: CrossAxisAlignment.start,
                children: [
                  Text(
                    l.autoCaptureRestrictedTitle,
                    style: const TextStyle(
                      fontSize: 13,
                      fontWeight: FontWeight.w600,
                    ),
                  ),
                  const SizedBox(height: 4),
                  Text(
                    l.autoCaptureRestrictedDesc,
                    style: TextStyle(
                      fontSize: 12,
                      height: 1.5,
                      color: Theme.of(context).hintColor,
                    ),
                  ),
                  const SizedBox(height: 10),
                  BeeButton(
                    key: const ValueKey('auto-capture-open-app-info'),
                    label: l.autoCaptureOpenAppInfo,
                    kind: BeeButtonKind.secondary,
                    compact: true,
                    onPressed: () =>
                        _openPermission(AutoCapturePermissionKind.appInfo),
                  ),
                ],
              ),
            ),
          ],
        ),
      ),
    );
  }

  Widget _buildPermissionsCard(BuildContext context, AppLocalizations l) {
    final items = [
      (
        kind: AutoCapturePermissionKind.accessibility,
        icon: 'Accessibility',
        title: l.autoCapturePermAccessibility,
        desc: l.autoCapturePermAccessibilityDesc,
        granted: _permissions.accessibility,
        okLabel: l.autoCaptureStatusEnabled,
        missLabel: l.autoCaptureStatusDisabled,
      ),
      (
        kind: AutoCapturePermissionKind.notification,
        icon: 'Bell',
        title: l.autoCapturePermNotification,
        desc: l.autoCapturePermNotificationDesc,
        granted: _permissions.notification,
        okLabel: l.autoCaptureStatusEnabled,
        missLabel: l.autoCaptureStatusDisabled,
      ),
      (
        kind: AutoCapturePermissionKind.overlay,
        icon: 'Layers',
        title: l.autoCapturePermOverlay,
        desc: l.autoCapturePermOverlayDesc,
        granted: _permissions.overlay,
        okLabel: l.autoCaptureStatusEnabled,
        missLabel: l.autoCaptureStatusDisabled,
      ),
      (
        kind: AutoCapturePermissionKind.battery,
        icon: 'BatteryCharging',
        title: l.autoCapturePermBattery,
        desc: l.autoCapturePermBatteryDesc,
        granted: _permissions.battery,
        okLabel: l.autoCaptureStatusExempt,
        missLabel: l.autoCaptureStatusNotExempt,
      ),
      (
        kind: AutoCapturePermissionKind.sms,
        icon: 'MessageSquare',
        title: l.autoCapturePermSms,
        desc: l.autoCapturePermSmsDesc,
        granted: _permissions.sms,
        okLabel: l.autoCaptureStatusGranted,
        missLabel: l.autoCaptureStatusOptionalNotGranted,
      ),
    ];

    return _groupedSurface(
      context,
      [
        for (final item in items)
          BeeMenuRow(
            key: ValueKey('auto-capture-perm-${item.kind.wireName}'),
            title: item.title,
            subtitle: item.desc,
            leading: BeeLineIcon(item.icon, size: 20),
            trailing: BeeStatusPill(
              label: item.granted ? item.okLabel : item.missLabel,
              tone: item.granted ? BeeTone.success : BeeTone.warning,
              busy: _loading,
            ),
            onTap: () => _openPermission(item.kind),
          ),
      ],
    );
  }

  Widget _buildControlsCard(BuildContext context, AppLocalizations l) =>
      _groupedSurface(
        context,
        [
          BeeToggleRow(
            key: const ValueKey('auto-capture-master-toggle'),
            title: l.autoCaptureMasterTitle,
            subtitle: l.autoCaptureMasterDesc,
            leading: const BeeLineIcon('Zap', size: 20),
            value: _settings.masterEnabled,
            onChanged: (_loading || _saving)
                ? null
                : (v) => _applySettings(
                      _settings.copyWith(masterEnabled: v),
                    ),
          ),
          BeeToggleRow(
            key: const ValueKey('auto-capture-autoconfirm-toggle'),
            title: l.autoCaptureAutoConfirmTitle,
            subtitle: l.autoCaptureAutoConfirmDesc,
            leading: const BeeLineIcon('Clock', size: 20),
            value: _settings.autoConfirmEnabled,
            onChanged: (_loading || _saving)
                ? null
                : (v) => _applySettings(
                      _settings.copyWith(autoConfirmEnabled: v),
                    ),
          ),
        ],
      );
  Widget _buildMonitoredAppsCard(BuildContext context, AppLocalizations l) {
    final apps = [
      (
        pkg: 'com.tencent.mm',
        label: l.autoCaptureAppWechat,
        desc: l.autoCaptureAppWechatDesc,
      ),
      (
        pkg: 'com.eg.android.AlipayGphone',
        label: l.autoCaptureAppAlipay,
        desc: l.autoCaptureAppAlipayDesc,
      ),
      (
        pkg: 'com.unionpay',
        label: l.autoCaptureAppUnionPay,
        desc: l.autoCaptureAppUnionPayDesc,
      ),
      (
        pkg: 'com.sankuai.meituan',
        label: l.autoCaptureAppMeituan,
        desc: l.autoCaptureAppMeituanDesc,
      ),
      (
        pkg: 'com.jingdong.app.mall',
        label: l.autoCaptureAppJd,
        desc: l.autoCaptureAppJdDesc,
      ),
      (
        pkg: AutoCaptureSettingsState.sourceBankNotifications,
        label: l.autoCaptureAppBanks,
        desc: l.autoCaptureAppBanksDesc,
      ),
      (
        pkg: AutoCaptureSettingsState.sourceSmsBroadcast,
        label: l.autoCaptureAppSms,
        desc: l.autoCaptureAppSmsDesc,
      ),
    ];

    final enabledSet = _settings.monitoredPackages.toSet();
    return _groupedSurface(
      context,
      [
        for (final app in apps)
          BeeCheckTile(
            key: ValueKey('auto-capture-app-${app.pkg}'),
            label: app.label,
            subtitle: app.desc,
            value: enabledSet.contains(app.pkg),
            onChanged: (_loading || _saving)
                ? null
                : (checked) {
                    final next = List<String>.from(_settings.monitoredPackages);
                    if (checked) {
                      if (!next.contains(app.pkg)) next.add(app.pkg);
                    } else {
                      next.remove(app.pkg);
                    }
                    _applySettings(_settings.copyWith(monitoredPackages: next));
                  },
          ),
      ],
    );
  }

  Widget _buildCustomRulesCard(BuildContext context, AppLocalizations l) {
    final theme = Theme.of(context);
    final cards = BeeCardTheme.of(context);
    final rules = _settings.customRules;
    return BeeSurface(
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.stretch,
        children: [
          Text(
            l.autoCaptureCustomRulesHint,
            style: TextStyle(
              fontSize: 12,
              height: 1.45,
              color: theme.hintColor,
            ),
          ),
          const SizedBox(height: 10),
          if (rules.isEmpty)
            Container(
              padding: const EdgeInsets.symmetric(horizontal: 12, vertical: 10),
              decoration: BoxDecoration(
                color: cards.soft,
                borderRadius: BorderRadius.circular(14),
              ),
              child: Text(
                l.autoCaptureCustomRulesEmpty,
                style: TextStyle(fontSize: 12, color: theme.hintColor),
              ),
            )
          else
            for (var i = 0; i < rules.length; i++) ...[
              if (i > 0) Divider(height: 12, color: theme.dividerColor),
              _buildRuleRow(context, l, rules[i]),
            ],
          const SizedBox(height: 12),
          BeeButton(
            key: const ValueKey('auto-capture-add-rule-btn'),
            label: l.autoCaptureAddRule,
            kind: BeeButtonKind.secondary,
            icon: const BeeLineIcon('Plus', size: 18),
            onPressed: (_loading || _saving) ? null : () => _openRuleDialog(),
          ),
        ],
      ),
    );
  }

  Widget _buildRuleRow(
    BuildContext context,
    AppLocalizations l,
    CustomCaptureRule rule,
  ) {
    final theme = Theme.of(context);
    final cards = BeeCardTheme.of(context);
    final accent = theme.colorScheme.primary;
    final channelLabel = switch (rule.channel) {
      CustomCaptureChannel.accessibility => l.autoCaptureChannelAccessibility,
      CustomCaptureChannel.notification => l.autoCaptureChannelNotification,
      CustomCaptureChannel.both => l.autoCaptureChannelBoth,
    };
    final pkgText = rule.packageName == '*'
        ? l.autoCaptureRuleAnyPackage
        : rule.packageName;
    final detailText = rule.keywords.isEmpty
        ? pkgText
        : '$pkgText · ${rule.keywords.join(', ')}';
    const scale = 36 / 52;

    return Row(
      key: ValueKey('auto-capture-rule-row-${rule.id}'),
      crossAxisAlignment: CrossAxisAlignment.center,
      children: [
        Expanded(
          child: InkWell(
            onTap: (_loading || _saving)
                ? null
                : () => _openRuleDialog(existing: rule),
            borderRadius: BorderRadius.circular(12),
            child: Padding(
              padding: const EdgeInsets.symmetric(vertical: 4),
              child: Column(
                crossAxisAlignment: CrossAxisAlignment.start,
                children: [
                  Wrap(
                    spacing: 6,
                    runSpacing: 4,
                    crossAxisAlignment: WrapCrossAlignment.center,
                    children: [
                      Text(
                        rule.name,
                        style: const TextStyle(
                          fontSize: 14,
                          fontWeight: FontWeight.w500,
                        ),
                      ),
                      Container(
                        padding: const EdgeInsets.symmetric(
                          horizontal: 7,
                          vertical: 2,
                        ),
                        decoration: BoxDecoration(
                          color: cards.soft,
                          borderRadius: BorderRadius.circular(99),
                        ),
                        child: Text(
                          channelLabel,
                          style: TextStyle(
                            fontSize: 10,
                            fontWeight: FontWeight.w600,
                            color: theme.hintColor,
                          ),
                        ),
                      ),
                    ],
                  ),
                  const SizedBox(height: 2),
                  Text(
                    detailText,
                    maxLines: 2,
                    overflow: TextOverflow.ellipsis,
                    style: TextStyle(fontSize: 11, color: theme.hintColor),
                  ),
                ],
              ),
            ),
          ),
        ),
        SizedBox(
          width: 44,
          height: 44,
          child: Center(
            child: Transform.scale(
              scale: scale,
              child: Switch(
                key: ValueKey('auto-capture-rule-toggle-${rule.id}'),
                value: rule.enabled,
                onChanged: (_loading || _saving)
                    ? null
                    : (v) => _toggleRuleEnabled(rule, v),
                materialTapTargetSize: MaterialTapTargetSize.shrinkWrap,
                trackOutlineWidth: const WidgetStatePropertyAll(1 / scale),
                trackOutlineColor: WidgetStatePropertyAll(
                  rule.enabled ? accent : theme.hintColor,
                ),
                trackColor: WidgetStatePropertyAll(
                  rule.enabled ? accent : cards.soft,
                ),
                thumbColor: WidgetStatePropertyAll(
                  rule.enabled ? theme.colorScheme.onPrimary : theme.hintColor,
                ),
              ),
            ),
          ),
        ),
        BeeIconButton(
          key: ValueKey('auto-capture-rule-delete-${rule.id}'),
          label: l.autoCaptureDeleteRule,
          icon: BeeLineIcon(
            'Trash2',
            size: 18,
            color: theme.colorScheme.error,
          ),
          onPressed: (_loading || _saving) ? null : () => _deleteRule(rule),
        ),
      ],
    );
  }

  Widget _buildSimulationCard(BuildContext context, AppLocalizations l) =>
      BeeSurface(
        child: Column(
          crossAxisAlignment: CrossAxisAlignment.stretch,
          children: [
            Text(
              l.autoCaptureTestTitle,
              style: const TextStyle(fontSize: 14, fontWeight: FontWeight.w600),
            ),
            const SizedBox(height: 6),
            Text(
              l.autoCaptureTestDesc,
              style: TextStyle(
                fontSize: 12,
                height: 1.5,
                color: Theme.of(context).hintColor,
              ),
            ),
            const SizedBox(height: 14),
            BeeButton(
              key: const ValueKey('auto-capture-simulate-btn'),
              label: l.autoCaptureSimulateButton,
              icon: const BeeLineIcon('Play', size: 18),
              loading: _simulating,
              onPressed: _loading ? null : _simulateTestOverlay,
            ),
          ],
        ),
      );

  Widget _groupedSurface(BuildContext context, List<Widget> rows) => BeeSurface(
        padding: const EdgeInsets.symmetric(horizontal: 6),
        child: Column(
          children: [
            for (var i = 0; i < rows.length; i++) ...[
              if (i > 0)
                Divider(
                  height: 1,
                  indent: 12,
                  endIndent: 12,
                  color: Theme.of(context).dividerColor,
                ),
              rows[i],
            ],
          ],
        ),
      );
}

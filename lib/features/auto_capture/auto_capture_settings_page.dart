import 'package:beecount_ui/beecount_ui.dart';
import 'package:beecount_ui/status_pill.dart';
import 'package:flutter/material.dart';
import 'package:flutter/services.dart';
import 'package:flutter_riverpod/flutter_riverpod.dart';

import '../../l10n/app_localizations.dart';
import '../../pages/shared/scaffold/widgets/page_scaffold.dart';
import 'auto_capture_channel.dart';

/// Abstracts native auto-capture bridge calls so widget tests stay deterministic.
abstract class AutoCaptureSettingsGateway {
  Future<AutoCapturePermissionsStatus> checkPermissions();
  Future<bool> openPermissionSetting(AutoCapturePermissionKind permission);
  Future<AutoCaptureSettingsState> getSettings();
  Future<bool> updateSettings(AutoCaptureSettingsState settings);
  Future<bool> triggerSimulatedPayment();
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
  Future<bool> triggerSimulatedPayment() async {
    try {
      return await AutoCaptureChannel.triggerSimulatedPayment();
    } on MissingPluginException {
      return false;
    }
  }
}

final autoCaptureSettingsGatewayProvider = Provider<AutoCaptureSettingsGateway>(
  (ref) => const _ChannelAutoCaptureSettingsGateway(),
);

class AutoCaptureSettingsPage extends ConsumerStatefulWidget {
  const AutoCaptureSettingsPage({super.key});

  @override
  ConsumerState<AutoCaptureSettingsPage> createState() =>
      _AutoCaptureSettingsPageState();
}

class _AutoCaptureSettingsPageState
    extends ConsumerState<AutoCaptureSettingsPage> with WidgetsBindingObserver {
  AutoCapturePermissionsStatus _permissions =
      AutoCapturePermissionsStatus.fromMap(null);
  AutoCaptureSettingsState _settings = AutoCaptureSettingsState.defaults();
  bool _loading = true;
  bool _saving = false;
  bool _simulating = false;
  Object? _loadError;
  int _loadSeq = 0;

  @override
  void initState() {
    super.initState();
    WidgetsBinding.instance.addObserver(this);
    _loadAll();
  }

  @override
  void dispose() {
    WidgetsBinding.instance.removeObserver(this);
    super.dispose();
  }

  @override
  void didChangeAppLifecycleState(AppLifecycleState state) {
    if (state == AppLifecycleState.resumed && !_loading) {
      _refreshPermissions();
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

  Future<void> _simulateTestOverlay() async {
    if (_simulating) return;
    final l = AppLocalizations.of(context);
    setState(() => _simulating = true);
    try {
      final gateway = ref.read(autoCaptureSettingsGatewayProvider);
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

      final shown = await gateway.triggerSimulatedPayment();
      if (!mounted) return;
      if (!shown) {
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

  @override
  Widget build(BuildContext context) {
    final l = AppLocalizations.of(context);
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
                BeeSectionLabel(l.autoCaptureSectionTest),
                _buildSimulationCard(context, l),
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
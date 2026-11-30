import 'package:beecount/features/auto_capture/auto_capture_channel.dart';
import 'package:beecount/features/auto_capture/auto_capture_settings_page.dart';
import 'package:beecount/l10n/app_localizations.dart';
import 'package:beecount/pages/settings/smart_billing/bindings/smart_billing_entries.dart';
import 'package:beecount/pages/settings/smart_billing_page.dart';
import 'package:beecount_ui/beecount_ui.dart';
import 'package:flutter/material.dart';
import 'package:flutter/services.dart';
import 'package:flutter_riverpod/flutter_riverpod.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:shared_preferences/shared_preferences.dart';

class _FakeGateway implements AutoCaptureSettingsGateway {
  _FakeGateway({
    required this.permissions,
    required this.settings,
  });

  AutoCapturePermissionsStatus permissions;
  AutoCaptureSettingsState settings;
  bool updateResult = true;
  bool simulateResult = true;
  final List<AutoCapturePermissionKind> openedPermissions = [];
  final List<AutoCaptureSettingsState> savedSettings = [];
  int simulateCalls = 0;
  int dismissTestCalls = 0;
  Locale? lastSimulateLocale;
  int checkCalls = 0;

  @override
  Future<AutoCapturePermissionsStatus> checkPermissions() async {
    checkCalls++;
    return permissions;
  }

  @override
  Future<bool> openPermissionSetting(
      AutoCapturePermissionKind permission) async {
    openedPermissions.add(permission);
    return true;
  }

  @override
  Future<AutoCaptureSettingsState> getSettings() async => settings;

  @override
  Future<bool> updateSettings(AutoCaptureSettingsState next) async {
    savedSettings.add(next);
    if (!updateResult) return false;
    settings = next;
    return true;
  }

  @override
  Future<bool> triggerSimulatedPayment({Locale? locale}) async {
    simulateCalls++;
    lastSimulateLocale = locale;
    return simulateResult;
  }

  @override
  Future<void> dismissTestOverlay() async {
    dismissTestCalls++;
  }
}

void main() {
  Future<void> pumpSettingsPage(
    WidgetTester tester, {
    required _FakeGateway gateway,
    Locale locale = const Locale('zh'),
    Brightness brightness = Brightness.light,
    Size size = const Size(398, 960),
    double textScale = 1.0,
  }) async {
    tester.view.physicalSize = size;
    tester.view.devicePixelRatio = 1;
    addTearDown(tester.view.resetPhysicalSize);
    addTearDown(tester.view.resetDevicePixelRatio);

    await tester.pumpWidget(
      ProviderScope(
        overrides: [
          autoCaptureSettingsGatewayProvider.overrideWithValue(gateway),
        ],
        child: MaterialApp(
          theme: beeTheme(brightness: brightness),
          locale: locale,
          localizationsDelegates: AppLocalizations.localizationsDelegates,
          supportedLocales: AppLocalizations.supportedLocales,
          builder: (context, child) => MediaQuery(
            data: MediaQuery.of(context)
                .copyWith(textScaler: TextScaler.linear(textScale)),
            child: child!,
          ),
          home: const AutoCaptureSettingsPage(),
        ),
      ),
    );
    await tester.pumpAndSettle();
  }

  testWidgets('权限状态展示、跳转系统设置与切回前台自动刷新', (tester) async {
    final gateway = _FakeGateway(
      permissions: const AutoCapturePermissionsStatus(
        accessibility: false,
        notification: true,
        overlay: false,
        battery: false,
        sdkInt: 36,
      ),
      settings: AutoCaptureSettingsState.defaults(),
    );

    await pumpSettingsPage(tester, gateway: gateway);
    final l = AppLocalizations.of(
        tester.element(find.byType(AutoCaptureSettingsPage)));

    expect(
      find.byKey(const ValueKey('auto-capture-restricted-banner')),
      findsOneWidget,
    );
    expect(find.text(l.autoCaptureStatusDisabled), findsNWidgets(2));
    expect(find.text(l.autoCaptureStatusEnabled), findsOneWidget);
    expect(find.text(l.autoCaptureStatusNotExempt), findsOneWidget);

    await tester.tap(find.byKey(const ValueKey('auto-capture-open-app-info')));
    await tester.pumpAndSettle();
    await tester.tap(
        find.byKey(const ValueKey('auto-capture-perm-accessibility')));
    await tester.pumpAndSettle();
    expect(gateway.openedPermissions, [
      AutoCapturePermissionKind.appInfo,
      AutoCapturePermissionKind.accessibility,
    ]);

    // Simulate user enabling permissions in System Settings and returning.
    gateway.permissions = const AutoCapturePermissionsStatus(
      accessibility: true,
      notification: true,
      overlay: true,
      battery: true,
      sdkInt: 36,
    );
    tester.binding.handleAppLifecycleStateChanged(AppLifecycleState.resumed);
    await tester.pumpAndSettle();

    expect(find.text(l.autoCaptureStatusEnabled), findsNWidgets(3));
    expect(find.text(l.autoCaptureStatusExempt), findsOneWidget);
    expect(find.text(l.autoCaptureStatusDisabled), findsNothing);
    expect(tester.takeException(), isNull);
  });

  testWidgets('总开关、3.5秒自动确认与监控应用开关同步持久化及失败回滚', (tester) async {
    final gateway = _FakeGateway(
      permissions: const AutoCapturePermissionsStatus(
        accessibility: true,
        notification: true,
        overlay: true,
        battery: true,
        sdkInt: 31,
      ),
      settings: AutoCaptureSettingsState.defaults(),
    );

    await pumpSettingsPage(tester, gateway: gateway);
    // Below Android 13, restricted banner is hidden.
    expect(
      find.byKey(const ValueKey('auto-capture-restricted-banner')),
      findsNothing,
    );

    final master = find.byKey(const ValueKey('auto-capture-master-toggle'));
    await tester.ensureVisible(master);
    await tester.tap(master);
    await tester.pumpAndSettle();
    expect(gateway.savedSettings.last.masterEnabled, isFalse);

    final autoConfirm =
        find.byKey(const ValueKey('auto-capture-autoconfirm-toggle'));
    await tester.ensureVisible(autoConfirm);
    await tester.tap(autoConfirm);
    await tester.pumpAndSettle();
    expect(gateway.savedSettings.last.autoConfirmEnabled, isFalse);

    final meituan =
        find.byKey(const ValueKey('auto-capture-app-com.sankuai.meituan'));
    await tester.ensureVisible(meituan);
    await tester.tap(meituan);
    await tester.pumpAndSettle();
    expect(
      gateway.savedSettings.last.monitoredPackages,
      isNot(contains('com.sankuai.meituan')),
    );

    // Failed update rolls back toggle state and displays error toast.
    gateway.updateResult = false;
    await tester.ensureVisible(master);
    await tester.tap(master);
    await tester.pumpAndSettle();
    expect(gateway.settings.masterEnabled, isFalse);
    expect(
      tester.widget<BeeToggleRow>(master).value,
      isFalse,
    );
    await tester.pump(const Duration(seconds: 3));
    expect(tester.takeException(), isNull);
  });

  testWidgets('模拟测试悬浮窗校验权限并区分自动/手动提示', (tester) async {
    final gateway = _FakeGateway(
      permissions: const AutoCapturePermissionsStatus(
        accessibility: true,
        notification: true,
        overlay: false,
        battery: true,
        sdkInt: 35,
      ),
      settings: AutoCaptureSettingsState.defaults(),
    );

    await pumpSettingsPage(tester, gateway: gateway);
    final l = AppLocalizations.of(
        tester.element(find.byType(AutoCaptureSettingsPage)));
    final simBtn = find.byKey(const ValueKey('auto-capture-simulate-btn'));

    await tester.ensureVisible(simBtn);
    await tester.tap(simBtn);
    await tester.pumpAndSettle();
    expect(gateway.simulateCalls, 0);
    expect(find.text(l.autoCaptureOverlayRequiredToast), findsOneWidget);

    gateway.permissions = const AutoCapturePermissionsStatus(
      accessibility: true,
      notification: true,
      overlay: true,
      battery: true,
      sdkInt: 35,
    );
    await tester.tap(simBtn);
    await tester.pumpAndSettle();
    expect(gateway.simulateCalls, 1);
    expect(find.text(l.autoCaptureSimulateAutoToast), findsOneWidget);

    final autoConfirm =
        find.byKey(const ValueKey('auto-capture-autoconfirm-toggle'));
    await tester.ensureVisible(autoConfirm);
    await tester.tap(autoConfirm);
    await tester.pumpAndSettle();

    await tester.ensureVisible(simBtn);
    await tester.tap(simBtn);
    await tester.pumpAndSettle();
    expect(gateway.simulateCalls, 2);
    expect(gateway.lastSimulateLocale, const Locale('zh'));
    expect(find.text(l.autoCaptureSimulateManualToast), findsOneWidget);
    await tester.pump(const Duration(seconds: 3));
    expect(tester.takeException(), isNull);
  });

  testWidgets('模拟测试悬浮窗在退到后台或返回离开页面时自动关闭', (tester) async {
    final gateway = _FakeGateway(
      permissions: const AutoCapturePermissionsStatus(
        accessibility: true,
        notification: true,
        overlay: true,
        battery: true,
        sdkInt: 36,
      ),
      settings: AutoCaptureSettingsState.defaults().copyWith(
        autoConfirmEnabled: false,
      ),
    );

    await pumpSettingsPage(tester, gateway: gateway, locale: const Locale('en'));
    final simBtn = find.byKey(const ValueKey('auto-capture-simulate-btn'));
    await tester.ensureVisible(simBtn);
    await tester.tap(simBtn);
    await tester.pumpAndSettle();
    expect(gateway.simulateCalls, 1);
    expect(gateway.lastSimulateLocale, const Locale('en'));
    expect(gateway.dismissTestCalls, 0);

    // Going to desktop / background dismisses active test overlay.
    tester.binding.handleAppLifecycleStateChanged(AppLifecycleState.paused);
    await tester.pump();
    expect(gateway.dismissTestCalls, 1);

    // Returning to foreground, re-triggering, and leaving page also dismisses test overlay.
    tester.binding.handleAppLifecycleStateChanged(AppLifecycleState.resumed);
    await tester.pump();
    await tester.tap(simBtn);
    await tester.pumpAndSettle();
    expect(gateway.simulateCalls, 2);
    await tester.pump(const Duration(seconds: 3));
    await tester.pumpWidget(const SizedBox.shrink());
    await tester.pumpAndSettle();
    expect(gateway.dismissTestCalls, 2);
    expect(tester.takeException(), isNull);
  });

  testWidgets('从智能记账入口打开自动记账设置且三语与320px深色1.4x无溢出', (tester) async {
    SharedPreferences.setMockInitialValues({});
    final gateway = _FakeGateway(
      permissions: const AutoCapturePermissionsStatus(
        accessibility: true,
        notification: false,
        overlay: true,
        battery: false,
        sdkInt: 36,
      ),
      settings: AutoCaptureSettingsState.defaults(),
    );

    for (final locale in [
      const Locale('zh'),
      const Locale.fromSubtags(languageCode: 'zh', countryCode: 'TW'),
      const Locale('en'),
    ]) {
      await pumpSettingsPage(
        tester,
        gateway: gateway,
        locale: locale,
        brightness: Brightness.dark,
        size: const Size(320, 568),
        textScale: 1.4,
      );
      final l = AppLocalizations.of(
          tester.element(find.byType(AutoCaptureSettingsPage)));
      expect(find.text(l.autoCaptureTitle), findsOneWidget);
      expect(find.text(l.autoCaptureSimulateButton), findsOneWidget);
      expect(tester.takeException(), isNull);
    }

    // Verify SmartBillingPage Android entry opens AutoCaptureSettingsPage.
    await tester.pumpWidget(const SizedBox.shrink());
    await tester.pumpAndSettle();
    tester.view.physicalSize = const Size(398, 960);
    tester.view.devicePixelRatio = 1;
    await tester.pumpWidget(
      ProviderScope(
        overrides: [
          smartBillingAvailabilityProvider.overrideWithValue(
            const SmartBillingAvailability(android: true, googlePlay: false),
          ),
          autoCaptureSettingsGatewayProvider.overrideWithValue(gateway),
        ],
        child: MaterialApp(
          theme: beeTheme(),
          locale: const Locale('zh'),
          localizationsDelegates: AppLocalizations.localizationsDelegates,
          supportedLocales: AppLocalizations.supportedLocales,
          home: const SmartBillingPage(),
        ),
      ),
    );
    await tester.pumpAndSettle();
    final smartL =
        AppLocalizations.of(tester.element(find.byType(SmartBillingPage)));
    final entry = find.widgetWithText(BeeMenuRow, smartL.autoCaptureEntryTitle);
    await tester.ensureVisible(entry);
    await tester.tap(entry);
    await tester.pumpAndSettle();
    expect(find.byType(AutoCaptureSettingsPage), findsOneWidget);
    expect(tester.takeException(), isNull);
  });

  testWidgets('可选短信权限、自定义规则增删改查与正则校验', (tester) async {
    final gateway = _FakeGateway(
      permissions: const AutoCapturePermissionsStatus(
        accessibility: true,
        notification: true,
        overlay: true,
        battery: true,
        sdkInt: 35,
        sms: false,
      ),
      settings: AutoCaptureSettingsState.defaults(),
    );

    await pumpSettingsPage(tester, gateway: gateway);
    final l = AppLocalizations.of(
        tester.element(find.byType(AutoCaptureSettingsPage)));

    // 5th permission row (SMS)
    expect(find.text(l.autoCaptureStatusOptionalNotGranted), findsOneWidget);
    final smsPerm = find.byKey(const ValueKey('auto-capture-perm-sms'));
    await tester.ensureVisible(smsPerm);
    gateway.permissions = const AutoCapturePermissionsStatus(
      accessibility: true,
      notification: true,
      overlay: true,
      battery: true,
      sdkInt: 35,
      sms: true,
    );
    await tester.tap(smsPerm);
    await tester.pumpAndSettle();
    expect(gateway.openedPermissions, contains(AutoCapturePermissionKind.sms));
    expect(find.text(l.autoCaptureStatusGranted), findsOneWidget);

    // 7th monitored source (SMS broadcast)
    final smsSource =
        find.byKey(const ValueKey('auto-capture-app-sms_broadcast'));
    await tester.ensureVisible(smsSource);
    await tester.tap(smsSource);
    await tester.pumpAndSettle();
    expect(
      gateway.savedSettings.last.monitoredPackages,
      isNot(contains(AutoCaptureSettingsState.sourceSmsBroadcast)),
    );

    // Empty custom rules hint -> add rule via preset + invalid regex check -> save
    expect(find.text(l.autoCaptureCustomRulesEmpty), findsOneWidget);
    final addBtn = find.byKey(const ValueKey('auto-capture-add-rule-btn'));
    await tester.ensureVisible(addBtn);
    await tester.tap(addBtn);
    await tester.pumpAndSettle();

    await tester.tap(find.byKey(const ValueKey('auto-capture-preset-pdd')));
    await tester.pumpAndSettle();
    await tester.enterText(
      find.byKey(const ValueKey('auto-capture-rule-amount-regex-input')),
      '([unclosed',
    );
    await tester.tap(find.byKey(const ValueKey('auto-capture-rule-save-btn')));
    await tester.pumpAndSettle();
    expect(find.text(l.autoCaptureRuleErrorRegex), findsOneWidget);

    // Fix regex and save
    await tester.enterText(
      find.byKey(const ValueKey('auto-capture-rule-amount-regex-input')),
      r'实付([0-9]+\.[0-9]+)',
    );
    await tester.tap(find.byKey(const ValueKey('auto-capture-rule-save-btn')));
    await tester.pumpAndSettle();

    expect(gateway.savedSettings.last.customRules, hasLength(1));
    final addedRule = gateway.savedSettings.last.customRules.single;
    expect(addedRule.packageName, 'com.xunmeng.pinduoduo');
    expect(addedRule.channel, CustomCaptureChannel.both);
    expect(find.byKey(ValueKey('auto-capture-rule-row-${addedRule.id}')),
        findsOneWidget);

    // Tap rule row to edit name and persist
    await tester.tap(find.byKey(ValueKey('auto-capture-rule-row-${addedRule.id}')));
    await tester.pumpAndSettle();
    await tester.enterText(
      find.byKey(const ValueKey('auto-capture-rule-name-input')),
      '拼多多旗舰店',
    );
    await tester.tap(find.byKey(const ValueKey('auto-capture-rule-save-btn')));
    await tester.pumpAndSettle();
    expect(gateway.savedSettings.last.customRules.single.name, '拼多多旗舰店');

    // Toggle rule off and delete
    final toggle =
        find.byKey(ValueKey('auto-capture-rule-toggle-${addedRule.id}'));
    await tester.ensureVisible(toggle);
    await tester.tap(toggle);
    await tester.pumpAndSettle();
    expect(gateway.savedSettings.last.customRules.single.enabled, isFalse);

    final del =
        find.byKey(ValueKey('auto-capture-rule-delete-${addedRule.id}'));
    await tester.ensureVisible(del);
    await tester.tap(del);
    await tester.pumpAndSettle();
    expect(gateway.savedSettings.last.customRules, isEmpty);
    expect(tester.takeException(), isNull);
  });

  testWidgets('自定义规则弹窗在320px深色1.4x下无溢出', (tester) async {
    final gateway = _FakeGateway(
      permissions: const AutoCapturePermissionsStatus(
        accessibility: true,
        notification: true,
        overlay: true,
        battery: true,
        sdkInt: 35,
      ),
      settings: AutoCaptureSettingsState.defaults().copyWith(
        customRules: const [
          CustomCaptureRule(
            id: 'r1',
            name: 'Long Custom Payment Rule Name',
            packageName: 'com.xunmeng.pinduoduo',
            keywords: ['Payment successful', 'Paid'],
          ),
        ],
      ),
    );

    await pumpSettingsPage(
      tester,
      gateway: gateway,
      locale: const Locale('en'),
      brightness: Brightness.dark,
      size: const Size(320, 568),
      textScale: 1.4,
    );
    final addBtn = find.byKey(const ValueKey('auto-capture-add-rule-btn'));
    await tester.ensureVisible(addBtn);
    await tester.tap(addBtn);
    await tester.pumpAndSettle();
    expect(find.byType(BeeDialog), findsOneWidget);
    expect(tester.takeException(), isNull);
  });

  testWidgets('iOS平台智能记账入口展示等价快捷指令自动化页面', (tester) async {
    SharedPreferences.setMockInitialValues({});
    final gateway = _FakeGateway(
      permissions: const AutoCapturePermissionsStatus(
        accessibility: false,
        notification: false,
        overlay: false,
        battery: false,
        sdkInt: 35,
      ),
      settings: AutoCaptureSettingsState.defaults(),
    );

    tester.view.physicalSize = const Size(398, 960);
    tester.view.devicePixelRatio = 1;
    addTearDown(tester.view.resetPhysicalSize);
    addTearDown(tester.view.resetDevicePixelRatio);

    await tester.pumpWidget(
      ProviderScope(
        overrides: [
          smartBillingAvailabilityProvider.overrideWithValue(
            const SmartBillingAvailability(android: false, googlePlay: false),
          ),
          autoCaptureSettingsGatewayProvider.overrideWithValue(gateway),
        ],
        child: MaterialApp(
          theme: beeTheme(),
          locale: const Locale('zh'),
          localizationsDelegates: AppLocalizations.localizationsDelegates,
          supportedLocales: AppLocalizations.supportedLocales,
          home: const SmartBillingPage(),
        ),
      ),
    );
    await tester.pumpAndSettle();
    final smartL =
        AppLocalizations.of(tester.element(find.byType(SmartBillingPage)));
    final iosEntry =
        find.widgetWithText(BeeMenuRow, smartL.autoCaptureIosEntryTitle);
    expect(iosEntry, findsOneWidget);
    await tester.ensureVisible(iosEntry);
    await tester.tap(iosEntry);
    await tester.pumpAndSettle();

    expect(find.byType(AutoCaptureSettingsPage), findsOneWidget);
    expect(
      find.byKey(const ValueKey('auto-capture-ios-boundary-card')),
      findsOneWidget,
    );
    expect(find.text('beecount://auto-billing?text='), findsOneWidget);
    expect(gateway.checkCalls, 0);

    String? copiedText;
    tester.binding.defaultBinaryMessenger
        .setMockMethodCallHandler(SystemChannels.platform, (call) async {
      if (call.method == 'Clipboard.setData') {
        copiedText = (call.arguments as Map)['text'] as String?;
      }
      return null;
    });
    addTearDown(() => tester.binding.defaultBinaryMessenger
        .setMockMethodCallHandler(SystemChannels.platform, null));

    final copyBtn = find.byKey(const ValueKey('auto-capture-ios-copy-url'));
    await tester.ensureVisible(copyBtn);
    await tester.tap(copyBtn);
    await tester.pumpAndSettle();
    expect(copiedText, 'beecount://auto-billing?text=');
    final pageL = AppLocalizations.of(
        tester.element(find.byType(AutoCaptureSettingsPage)));
    expect(find.text(pageL.autoCaptureIosLinkCopied), findsOneWidget);
    await tester.pump(const Duration(seconds: 3));
    expect(tester.takeException(), isNull);
  });
}

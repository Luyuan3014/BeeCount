import 'package:beecount/features/auto_capture/auto_capture_channel.dart';
import 'package:beecount/features/auto_capture/auto_capture_settings_page.dart';
import 'package:beecount/l10n/app_localizations.dart';
import 'package:beecount/pages/settings/smart_billing/bindings/smart_billing_entries.dart';
import 'package:beecount/pages/settings/smart_billing_page.dart';
import 'package:beecount_ui/beecount_ui.dart';
import 'package:flutter/material.dart';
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
  Future<bool> triggerSimulatedPayment() async {
    simulateCalls++;
    return simulateResult;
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
    expect(find.text(l.autoCaptureSimulateManualToast), findsOneWidget);
    await tester.pump(const Duration(seconds: 3));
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
}
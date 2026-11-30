import 'dart:async';

import 'dart:ui' show Locale;

import 'package:flutter/foundation.dart' show visibleForTesting;
import 'package:flutter/services.dart';
import 'package:flutter_riverpod/flutter_riverpod.dart';

import '../../ai/core/bill_info.dart';
import '../../ai/providers/ai_provider_config.dart';
import '../../ai/providers/ai_provider_manager.dart';
import '../../providers/ai_chat_providers.dart';
import '../../providers/database_providers.dart';
import '../../services/system/logger_service.dart';
import '../../utils/app_localizations_resolver.dart';
import 'auto_capture_repository.dart';

typedef AutoCaptureAiConfiguredCheck = Future<bool> Function();
typedef AutoCaptureTextExtractor = Future<List<BillInfo>> Function({
  required String text,
  required int ledgerId,
});
typedef AutoCaptureWidgetRefresher = Future<void> Function();

enum AutoCapturePermissionKind {
  accessibility('accessibility'),
  notification('notification'),
  overlay('overlay'),
  battery('battery'),
  sms('sms'),
  appInfo('app_info');

  const AutoCapturePermissionKind(this.wireName);
  final String wireName;
}

class AutoCapturePermissionsStatus {
  const AutoCapturePermissionsStatus({
    required this.accessibility,
    required this.notification,
    required this.overlay,
    required this.battery,
    required this.sdkInt,
    this.sms = false,
  });

  final bool accessibility;
  final bool notification;
  final bool overlay;
  final bool battery;
  final int sdkInt;
  final bool sms;

  factory AutoCapturePermissionsStatus.fromMap(Map<Object?, Object?>? raw) {
    return AutoCapturePermissionsStatus(
      accessibility: raw?['accessibility'] == true,
      notification: raw?['notification'] == true,
      overlay: raw?['overlay'] == true,
      battery: raw?['battery'] == true,
      sdkInt: (raw?['sdkInt'] as num?)?.toInt() ?? 33,
      sms: raw?['sms'] == true,
    );
  }
}

enum CustomCaptureChannel {
  accessibility('accessibility'),
  notification('notification'),
  both('both');

  const CustomCaptureChannel(this.wireName);
  final String wireName;

  static CustomCaptureChannel fromWire(String? raw) {
    switch (raw?.trim().toLowerCase()) {
      case 'accessibility':
        return CustomCaptureChannel.accessibility;
      case 'notification':
        return CustomCaptureChannel.notification;
      default:
        return CustomCaptureChannel.both;
    }
  }
}

class CustomCaptureRule {
  const CustomCaptureRule({
    required this.id,
    required this.name,
    required this.packageName,
    this.channel = CustomCaptureChannel.both,
    this.keywords = const <String>[],
    this.amountRegex = '',
    this.merchantRegex = '',
    this.accountHint = '',
    this.enabled = true,
  });

  final String id;
  final String name;
  final String packageName;
  final CustomCaptureChannel channel;
  final List<String> keywords;
  final String amountRegex;
  final String merchantRegex;
  final String accountHint;
  final bool enabled;

  factory CustomCaptureRule.fromMap(Map<Object?, Object?> raw) {
    final rawKeywords = raw['keywords'];
    final keywords = rawKeywords is List
        ? rawKeywords
            .whereType<String>()
            .map((e) => e.trim())
            .where((e) => e.isNotEmpty)
            .toList(growable: false)
        : const <String>[];
    return CustomCaptureRule(
      id: (raw['id'] as String? ?? '').trim(),
      name: (raw['name'] as String? ?? '').trim(),
      packageName: (raw['packageName'] as String? ?? '').trim(),
      channel: CustomCaptureChannel.fromWire(raw['channel'] as String?),
      keywords: keywords,
      amountRegex: (raw['amountRegex'] as String? ?? '').trim(),
      merchantRegex: (raw['merchantRegex'] as String? ?? '').trim(),
      accountHint: (raw['accountHint'] as String? ?? '').trim(),
      enabled: raw['enabled'] as bool? ?? true,
    );
  }

  Map<String, dynamic> toMap() => <String, dynamic>{
        'id': id,
        'name': name,
        'packageName': packageName,
        'channel': channel.wireName,
        'keywords': keywords,
        'amountRegex': amountRegex,
        'merchantRegex': merchantRegex,
        'accountHint': accountHint,
        'enabled': enabled,
      };

  CustomCaptureRule copyWith({
    String? id,
    String? name,
    String? packageName,
    CustomCaptureChannel? channel,
    List<String>? keywords,
    String? amountRegex,
    String? merchantRegex,
    String? accountHint,
    bool? enabled,
  }) {
    return CustomCaptureRule(
      id: id ?? this.id,
      name: name ?? this.name,
      packageName: packageName ?? this.packageName,
      channel: channel ?? this.channel,
      keywords: keywords ?? this.keywords,
      amountRegex: amountRegex ?? this.amountRegex,
      merchantRegex: merchantRegex ?? this.merchantRegex,
      accountHint: accountHint ?? this.accountHint,
      enabled: enabled ?? this.enabled,
    );
  }
}

class AutoCaptureSettingsState {
  static const String sourceBankNotifications = 'bank_notifications';
  static const String sourceSmsBroadcast = 'sms_broadcast';
  static const List<String> defaultMonitoredPackages = <String>[
    'com.tencent.mm',
    'com.eg.android.AlipayGphone',
    'com.unionpay',
    'com.sankuai.meituan',
    'com.jingdong.app.mall',
    sourceBankNotifications,
    sourceSmsBroadcast,
  ];

  const AutoCaptureSettingsState({
    required this.masterEnabled,
    required this.autoConfirmEnabled,
    required this.monitoredPackages,
    this.customRules = const <CustomCaptureRule>[],
  });

  factory AutoCaptureSettingsState.defaults() {
    return const AutoCaptureSettingsState(
      masterEnabled: true,
      autoConfirmEnabled: true,
      monitoredPackages: defaultMonitoredPackages,
      customRules: <CustomCaptureRule>[],
    );
  }

  final bool masterEnabled;
  final bool autoConfirmEnabled;
  final List<String> monitoredPackages;
  final List<CustomCaptureRule> customRules;

  factory AutoCaptureSettingsState.fromMap(Map<Object?, Object?>? raw) {
    if (raw == null) return AutoCaptureSettingsState.defaults();
    final rawList = raw['monitoredPackages'];
    final packages = rawList is List
        ? rawList.whereType<String>().map((s) => s.trim()).where((s) => s.isNotEmpty).toList()
        : List<String>.from(defaultMonitoredPackages);
    final rawRules = raw['customRules'];
    final rules = rawRules is List
        ? rawRules
            .whereType<Map<Object?, Object?>>()
            .map(CustomCaptureRule.fromMap)
            .where((r) => r.name.isNotEmpty && r.packageName.isNotEmpty)
            .toList(growable: false)
        : const <CustomCaptureRule>[];
    return AutoCaptureSettingsState(
      masterEnabled: raw['masterEnabled'] as bool? ?? true,
      autoConfirmEnabled: raw['autoConfirmEnabled'] as bool? ?? true,
      monitoredPackages: packages,
      customRules: rules,
    );
  }

  Map<String, dynamic> toMap() => <String, dynamic>{
        'masterEnabled': masterEnabled,
        'autoConfirmEnabled': autoConfirmEnabled,
        'monitoredPackages': monitoredPackages,
        'customRules': customRules.map((r) => r.toMap()).toList(growable: false),
      };

  AutoCaptureSettingsState copyWith({
    bool? masterEnabled,
    bool? autoConfirmEnabled,
    List<String>? monitoredPackages,
    List<CustomCaptureRule>? customRules,
  }) {
    return AutoCaptureSettingsState(
      masterEnabled: masterEnabled ?? this.masterEnabled,
      autoConfirmEnabled: autoConfirmEnabled ?? this.autoConfirmEnabled,
      monitoredPackages: monitoredPackages ?? this.monitoredPackages,
      customRules: customRules ?? this.customRules,
    );
  }
}

class AutoCaptureChannel {
  static const String channelName = 'com.tntlikely.beecount/auto_capture';
  static const Duration defaultAiTimeout = Duration(milliseconds: 3000);
  static const String _tag = 'AutoCaptureChannel';
  static const MethodChannel _defaultChannel = MethodChannel(channelName);

  static AutoCaptureChannel? _instance;
  static AutoCaptureWidgetRefresher? _widgetRefresher;

  final ProviderContainer _container;
  final MethodChannel _channel;
  final AutoCaptureAiConfiguredCheck _isAiConfigured;
  final AutoCaptureTextExtractor? _customExtractor;
  final Duration _aiTimeout;
  final AutoCaptureRepository _repository;

  AutoCaptureChannel._internal(
    this._container, {
    MethodChannel? channel,
    AutoCaptureAiConfiguredCheck? isAiConfigured,
    this._customExtractor,
    this._aiTimeout = defaultAiTimeout,
    AutoCaptureRepository? repository,
  })  : _channel = channel ?? _defaultChannel,
        _isAiConfigured = isAiConfigured ??
            (() => AIProviderManager.isCapabilityConfigured(
                  AICapabilityType.text,
                )),
        _repository = repository ?? AutoCaptureRepository(_container) {
    _channel.setMethodCallHandler(handleMethodCall);
  }

  static AutoCaptureChannel? get instance => _instance;

  AutoCaptureRepository get repository => _repository;

  static AutoCaptureChannel setup(ProviderContainer container) {
    _instance = AutoCaptureChannel._internal(container);
    logger.info(_tag, 'AutoCapture MethodChannel initialized');
    return _instance!;
  }

  static void setWidgetRefresher(AutoCaptureWidgetRefresher refresher) {
    _widgetRefresher = refresher;
  }

  static void clearWidgetRefresher() {
    _widgetRefresher = null;
  }

  static Future<bool> onAppForeground() async {
    final current = _instance;
    if (current == null) return false;
    return current.syncOnForeground();
  }

  static Future<void> syncMetadataOnPause() async {
    final current = _instance;
    if (current == null) return;
    await current.syncMetadataSnapshot();
  }

  static Future<AutoCapturePermissionsStatus> checkPermissions({
    MethodChannel? channel,
  }) async {
    final target = channel ?? _instance?._channel ?? _defaultChannel;
    final raw = await target.invokeMapMethod<Object?, Object?>('checkPermissions');
    return AutoCapturePermissionsStatus.fromMap(raw);
  }

  static Future<bool> openPermissionSetting(
    AutoCapturePermissionKind permission, {
    MethodChannel? channel,
  }) async {
    final target = channel ?? _instance?._channel ?? _defaultChannel;
    final ok = await target.invokeMethod<bool>(
      'openPermissionSetting',
      <String, dynamic>{'permission': permission.wireName},
    );
    return ok == true;
  }

  static Future<AutoCaptureSettingsState> getSettings({
    MethodChannel? channel,
  }) async {
    final target = channel ?? _instance?._channel ?? _defaultChannel;
    final raw = await target.invokeMapMethod<Object?, Object?>('getSettings');
    return AutoCaptureSettingsState.fromMap(raw);
  }

  static Future<bool> updateSettings(
    AutoCaptureSettingsState settings, {
    MethodChannel? channel,
  }) async {
    final target = channel ?? _instance?._channel ?? _defaultChannel;
    final ok = await target.invokeMethod<bool>('updateSettings', settings.toMap());
    return ok == true;
  }

  static Future<bool> triggerSimulatedPayment({
    Locale? locale,
    MethodChannel? channel,
  }) async {
    final target = channel ?? _instance?._channel ?? _defaultChannel;
    final isEnglish = locale != null &&
        !resolveAppLocalizations(locale).localeName.startsWith('zh');
    final payload = isEnglish
        ? const <String, dynamic>{
            'simulatePipeline': true,
            'rawText': 'WeChat Pay: Paid ¥18.50 to Luckin Coffee',
            'packageName': 'com.tencent.mm',
            'title': 'WeChat Pay',
          }
        : const <String, dynamic>{
            'simulatePipeline': true,
            'rawText': '微信支付：您已向瑞幸咖啡付款18.50元',
            'packageName': 'com.tencent.mm',
            'title': '微信支付',
          };
    final ok = await target.invokeMethod<bool>('triggerTestOverlay', payload);
    return ok == true;
  }

  static Future<void> dismissTestOverlay({
    MethodChannel? channel,
  }) async {
    final target = channel ?? _instance?._channel ?? _defaultChannel;
    await target.invokeMethod<bool>(
      'dismissOverlay',
      const <String, dynamic>{'onlyTest': true},
    );
  }

  @visibleForTesting
  factory AutoCaptureChannel.forTesting(
    ProviderContainer container, {
    MethodChannel? channel,
    AutoCaptureAiConfiguredCheck? isAiConfigured,
    AutoCaptureTextExtractor? customExtractor,
    Duration aiTimeout = defaultAiTimeout,
    AutoCaptureRepository? repository,
  }) {
    return AutoCaptureChannel._internal(
      container,
      channel: channel,
      isAiConfigured: isAiConfigured,
      customExtractor: customExtractor,
      aiTimeout: aiTimeout,
      repository: repository,
    );
  }

  Future<bool> syncOnForeground() async {
    final consumedNativeWrites =
        await _repository.consumePendingNativeWritesIfNeeded();
    await syncMetadataSnapshot();
    return consumedNativeWrites;
  }

  Future<void> syncMetadataSnapshot() async {
    try {
      final snapshot = await _repository.buildMetadataSnapshot();
      await _channel.invokeMethod<dynamic>('getMetadataSnapshot', snapshot);
    } on MissingPluginException {
      // Safe no-op in pure Dart/widget tests without native MethodChannel host.
    } catch (e, st) {
      logger.warning(_tag, '同步元数据快照到原生缓存失败: $e\n$st');
    }
  }

  @visibleForTesting
  Future<dynamic> handleMethodCall(MethodCall call) async {
    switch (call.method) {
      case 'parseRawPaymentText':
        return _handleParseRawPaymentText(call.arguments);
      case 'commitAutoTransaction':
        return _handleCommitAutoTransaction(call.arguments);
      case 'getMetadataSnapshot':
        return _repository.buildMetadataSnapshot();
      default:
        throw MissingPluginException('Not implemented: ${call.method}');
    }
  }

  Future<bool> _handleCommitAutoTransaction(dynamic arguments) async {
    if (arguments is! Map) return false;
    final normalized = <String, dynamic>{
      for (final entry in arguments.entries)
        if (entry.key != null) entry.key.toString(): entry.value,
    };
    final ok = await _repository.commitTransaction(normalized);
    if (ok && _widgetRefresher != null) {
      unawaited(_safeRefreshWidget());
    }
    return ok;
  }

  Future<void> _safeRefreshWidget() async {
    try {
      await _widgetRefresher?.call();
    } catch (e) {
      logger.warning(_tag, '自动记账后刷新桌面小组件失败: $e');
    }
  }

  Future<Map<String, dynamic>?> _handleParseRawPaymentText(
    dynamic arguments,
  ) async {
    if (arguments is! Map) return null;
    final rawText = arguments['rawText'];
    if (rawText is! String || rawText.trim().isEmpty) return null;

    try {
      final configured = await _isAiConfigured();
      if (!configured) {
        logger.debug(_tag, '文本 AI 未配置，跳过 parseRawPaymentText 兜底');
        return null;
      }

      final ledgerId = _resolveLedgerId();
      final extractor = _customExtractor ?? _defaultExtractTextBills;
      final bills = await extractor(text: rawText, ledgerId: ledgerId)
          .timeout(_aiTimeout);

      final firstValid = _pickFirstValidBill(bills);
      if (firstValid == null) return null;

      final note = (firstValid.note ?? '').trim();
      final mappedType = switch (firstValid.type) {
        BillType.income => 'income',
        BillType.transfer => 'transfer',
        _ => 'expense',
      };
      final accountName = mappedType == 'transfer'
          ? (firstValid.fromAccount ?? firstValid.account ?? '').trim()
          : (firstValid.account ?? firstValid.fromAccount ?? '').trim();
      final toAccountName =
          mappedType == 'transfer' ? (firstValid.toAccount ?? '').trim() : '';
      return <String, dynamic>{
        'type': mappedType,
        'amount': firstValid.amount!.abs(),
        'merchant': note,
        'categoryName': mappedType == 'transfer'
            ? '转账'
            : (firstValid.category ?? '').trim(),
        'accountName': accountName,
        if (toAccountName.isNotEmpty) 'toAccountName': toAccountName,
        'note': note,
        if (firstValid.tags != null && firstValid.tags!.isNotEmpty)
          'tags': firstValid.tags,
      };
    } on TimeoutException {
      logger.warning(
        _tag,
        'parseRawPaymentText AI 超时 (${_aiTimeout.inMilliseconds}ms)，降级为本地正则',
      );
      return null;
    } catch (e, st) {
      logger.warning(_tag, 'parseRawPaymentText 失败，降级为本地正则: $e\n$st');
      return null;
    }
  }

  Future<List<BillInfo>> _defaultExtractTextBills({
    required String text,
    required int ledgerId,
  }) {
    return _container
        .read(aiBookkeeperProvider)
        .extractTextBills(text: text, ledgerId: ledgerId);
  }

  int _resolveLedgerId() {
    try {
      final id = _container.read(currentLedgerIdProvider);
      return id > 0 ? id : 1;
    } catch (_) {
      return 1;
    }
  }

  BillInfo? _pickFirstValidBill(List<BillInfo> bills) {
    for (final bill in bills) {
      final amount = bill.amount;
      if (amount != null && amount.isFinite && amount.abs() > 0) {
        return bill;
      }
    }
    return null;
  }

  @visibleForTesting
  void dispose() {
    _channel.setMethodCallHandler(null);
    if (identical(_instance, this)) {
      _instance = null;
    }
  }
}
import 'dart:async';

import 'package:flutter/foundation.dart' show visibleForTesting;
import 'package:flutter/services.dart';
import 'package:flutter_riverpod/flutter_riverpod.dart';

import '../../ai/core/bill_info.dart';
import '../../ai/providers/ai_provider_config.dart';
import '../../ai/providers/ai_provider_manager.dart';
import '../../providers/ai_chat_providers.dart';
import '../../providers/database_providers.dart';
import '../../services/system/logger_service.dart';
import 'auto_capture_repository.dart';

typedef AutoCaptureAiConfiguredCheck = Future<bool> Function();
typedef AutoCaptureTextExtractor = Future<List<BillInfo>> Function({
  required String text,
  required int ledgerId,
});
typedef AutoCaptureWidgetRefresher = Future<void> Function();

class AutoCaptureChannel {
  static const String channelName = 'com.tntlikely.beecount/auto_capture';
  static const Duration defaultAiTimeout = Duration(milliseconds: 3000);
  static const String _tag = 'AutoCaptureChannel';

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
  })  : _channel = channel ?? const MethodChannel(channelName),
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
      return <String, dynamic>{
        'type': firstValid.type == BillType.income ? 'income' : 'expense',
        'amount': firstValid.amount!.abs(),
        'merchant': note,
        'categoryName': (firstValid.category ?? '').trim(),
        'accountName':
            (firstValid.account ?? firstValid.fromAccount ?? '').trim(),
        'note': note,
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

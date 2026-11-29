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

typedef AutoCaptureAiConfiguredCheck = Future<bool> Function();
typedef AutoCaptureTextExtractor = Future<List<BillInfo>> Function({
  required String text,
  required int ledgerId,
});

class AutoCaptureChannel {
  static const String channelName = 'com.tntlikely.beecount/auto_capture';
  static const Duration defaultAiTimeout = Duration(milliseconds: 3000);
  static const String _tag = 'AutoCaptureChannel';

  static AutoCaptureChannel? _instance;

  final ProviderContainer _container;
  final MethodChannel _channel;
  final AutoCaptureAiConfiguredCheck _isAiConfigured;
  final AutoCaptureTextExtractor? _customExtractor;
  final Duration _aiTimeout;

  AutoCaptureChannel._internal(
    this._container, {
    MethodChannel? channel,
    AutoCaptureAiConfiguredCheck? isAiConfigured,
    this._customExtractor,
    this._aiTimeout = defaultAiTimeout,
  })  : _channel = channel ?? const MethodChannel(channelName),
        _isAiConfigured = isAiConfigured ??
            (() => AIProviderManager.isCapabilityConfigured(
                  AICapabilityType.text,
                )) {
    _channel.setMethodCallHandler(handleMethodCall);
  }

  static AutoCaptureChannel setup(ProviderContainer container) {
    _instance = AutoCaptureChannel._internal(container);
    logger.info(_tag, 'AutoCapture MethodChannel initialized');
    return _instance!;
  }

  @visibleForTesting
  factory AutoCaptureChannel.forTesting(
    ProviderContainer container, {
    MethodChannel? channel,
    AutoCaptureAiConfiguredCheck? isAiConfigured,
    AutoCaptureTextExtractor? customExtractor,
    Duration aiTimeout = defaultAiTimeout,
  }) {
    return AutoCaptureChannel._internal(
      container,
      channel: channel,
      isAiConfigured: isAiConfigured,
      customExtractor: customExtractor,
      aiTimeout: aiTimeout,
    );
  }

  @visibleForTesting
  Future<dynamic> handleMethodCall(MethodCall call) async {
    switch (call.method) {
      case 'parseRawPaymentText':
        return _handleParseRawPaymentText(call.arguments);
      default:
        throw MissingPluginException('Not implemented: ${call.method}');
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

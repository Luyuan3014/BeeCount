import 'dart:async';
import 'dart:io';

import 'package:drift/native.dart';
import 'package:flutter/services.dart';
import 'package:flutter_riverpod/flutter_riverpod.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:shared_preferences/shared_preferences.dart';

import 'package:beecount/ai/core/ai_extraction_context.dart';
import 'package:beecount/ai/core/ai_extraction_engine.dart';
import 'package:beecount/ai/core/bill_info.dart';
import 'package:beecount/data/db.dart';
import 'package:beecount/data/repositories/local/local_repository.dart';
import 'package:beecount/features/auto_capture/auto_capture_channel.dart';
import 'package:beecount/providers/ai_chat_providers.dart';
import 'package:beecount/providers/database_providers.dart';

class _FakeExtractionEngine implements AiExtractionEngine {
  final Future<List<BillInfo>> Function(String text, AiExtractionContext ctx)
      onExtractText;

  _FakeExtractionEngine(this.onExtractText);

  @override
  Future<List<BillInfo>> extractFromText(
    String text,
    AiExtractionContext context, {
    String billGuard = '',
  }) =>
      onExtractText(text, context);

  @override
  Future<List<BillInfo>> extractFromImage(
    File image,
    AiExtractionContext context, {
    String billGuard = '',
  }) async =>
      const [];

  @override
  Future<AudioExtractionResult> extractFromAudio(
    File audio,
    AiExtractionContext context,
  ) async =>
      const AudioExtractionResult();

  @override
  Future<String?> speechToText(File audio) async => null;
}

void main() {
  TestWidgetsFlutterBinding.ensureInitialized();

  const codec = StandardMethodCodec();

  Future<dynamic> invokeChannel(String method, dynamic args) async {
    final encoded = codec.encodeMethodCall(MethodCall(method, args));
    final completer = Completer<dynamic>();
    await TestDefaultBinaryMessengerBinding.instance.defaultBinaryMessenger
        .handlePlatformMessage(
      AutoCaptureChannel.channelName,
      encoded,
      (ByteData? reply) {
        if (reply == null) {
          completer.complete(null);
        } else {
          completer.complete(codec.decodeEnvelope(reply));
        }
      },
    );
    return completer.future;
  }

  setUp(() {
    SharedPreferences.setMockInitialValues({});
  });

  test('parseRawPaymentText returns null when text AI is not configured',
      () async {
    final container = ProviderContainer();
    var extractorCalled = false;
    final bridge = AutoCaptureChannel.forTesting(
      container,
      isAiConfigured: () async => false,
      customExtractor: ({required text, required ledgerId}) async {
        extractorCalled = true;
        return const [];
      },
    );

    final result = await invokeChannel('parseRawPaymentText', {
      'rawText': '微信支付扣款18.50元',
      'packageName': 'com.tencent.mm',
    });

    expect(result, isNull);
    expect(extractorCalled, isFalse);

    bridge.dispose();
    container.dispose();
  });

  test('parseRawPaymentText maps AiBookkeeper BillInfo through real provider',
      () async {
    final db = BeeDatabase.forTesting(NativeDatabase.memory());
    final repo = LocalRepository(db);
    final ledgerId = await repo.createLedger(name: '测试账本');
    await repo.createCategory(name: '餐饮', kind: 'expense');

    String? capturedText;
    int? capturedLedgerId;
    final container = ProviderContainer(
      overrides: [
        databaseProvider.overrideWithValue(db),
        repositoryProvider.overrideWithValue(repo),
        currentLedgerIdProvider.overrideWith((ref) => ledgerId),
        aiExtractionEngineProvider.overrideWithValue(
          _FakeExtractionEngine((text, ctx) async {
            capturedText = text;
            capturedLedgerId = ledgerId;
            return [
              BillInfo(
                amount: -28.5,
                time: DateTime(2026, 11, 28, 12, 0),
                note: '星巴克',
                category: '餐饮',
                type: BillType.expense,
                account: '招商银行',
                confidence: 0.92,
              ),
            ];
          }),
        ),
      ],
    );

    final bridge = AutoCaptureChannel.forTesting(
      container,
      isAiConfigured: () async => true,
    );

    final result = await invokeChannel('parseRawPaymentText', {
      'rawText': '【招商银行】您尾号6688信用卡消费28.50元人民币',
      'packageName': 'com.android.mms',
    });

    expect(capturedText, '【招商银行】您尾号6688信用卡消费28.50元人民币');
    expect(capturedLedgerId, ledgerId);
    expect(result, {
      'type': 'expense',
      'amount': 28.5,
      'merchant': '星巴克',
      'categoryName': '餐饮',
      'accountName': '招商银行',
      'note': '星巴克',
    });

    bridge.dispose();
    container.dispose();
    await db.close();
  });

  test('parseRawPaymentText handles income bill type', () async {
    final container = ProviderContainer();
    final bridge = AutoCaptureChannel.forTesting(
      container,
      isAiConfigured: () async => true,
      customExtractor: ({required text, required ledgerId}) async => [
        BillInfo(
          amount: 150.0,
          note: '张三转账',
          category: '收红包',
          type: BillType.income,
          account: '微信',
        ),
      ],
    );

    final result = await invokeChannel('parseRawPaymentText', {
      'rawText': '微信收到150元',
      'packageName': 'com.tencent.mm',
    });

    expect(result, {
      'type': 'income',
      'amount': 150.0,
      'merchant': '张三转账',
      'categoryName': '收红包',
      'accountName': '微信',
      'note': '张三转账',
    });

    bridge.dispose();
    container.dispose();
  });

  test('parseRawPaymentText returns null when AI extraction exceeds timeout',
      () async {
    final container = ProviderContainer();
    final bridge = AutoCaptureChannel.forTesting(
      container,
      isAiConfigured: () async => true,
      aiTimeout: const Duration(milliseconds: 80),
      customExtractor: ({required text, required ledgerId}) async {
        await Future<void>.delayed(const Duration(milliseconds: 300));
        return [
          const BillInfo(amount: -18.5, note: '瑞幸咖啡', type: BillType.expense),
        ];
      },
    );

    final result = await invokeChannel('parseRawPaymentText', {
      'rawText': '消费18.50元',
      'packageName': 'com.tencent.mm',
    });

    expect(result, isNull);

    bridge.dispose();
    container.dispose();
  });

  test('parseRawPaymentText returns null on AI error or invalid amount',
      () async {
    final container = ProviderContainer();
    final throwingBridge = AutoCaptureChannel.forTesting(
      container,
      isAiConfigured: () async => true,
      customExtractor: ({required text, required ledgerId}) async {
        throw StateError('network failed');
      },
    );

    expect(
      await invokeChannel('parseRawPaymentText', {
        'rawText': '消费18.50元',
        'packageName': 'com.tencent.mm',
      }),
      isNull,
    );
    throwingBridge.dispose();

    final zeroAmountBridge = AutoCaptureChannel.forTesting(
      container,
      isAiConfigured: () async => true,
      customExtractor: ({required text, required ledgerId}) async => const [
        BillInfo(amount: 0, note: '无效', type: BillType.expense),
      ],
    );
    expect(
      await invokeChannel('parseRawPaymentText', {
        'rawText': '消费18.50元',
        'packageName': 'com.tencent.mm',
      }),
      isNull,
    );
    zeroAmountBridge.dispose();
    container.dispose();
  });
}

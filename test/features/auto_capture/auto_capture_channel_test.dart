import 'dart:async';
import 'dart:io';
import 'dart:ui' show Locale;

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
import 'package:beecount/features/auto_capture/auto_capture_repository.dart';
import 'package:beecount/providers/ai_chat_providers.dart';
import 'package:beecount/providers/budget_providers.dart';
import 'package:beecount/providers/calendar_providers.dart';
import 'package:beecount/providers/database_providers.dart';
import 'package:beecount/providers/statistics_providers.dart';
import 'package:beecount/providers/ui_state_providers.dart';
import 'package:beecount/services/platform/app_link_service.dart';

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

  test(
      'commitAutoTransaction writes Drift row, matches metadata, deduplicates within 10s, and refreshes Riverpod state',
      () async {
    final db = BeeDatabase.forTesting(NativeDatabase.memory());
    final repo = LocalRepository(db);
    final ledgerId = await repo.createLedger(name: '默认账本', currency: 'CNY');
    final parentFoodId = await repo.createCategory(name: '餐饮', kind: 'expense');
    final coffeeId = await repo.createSubCategory(
      parentId: parentFoodId,
      name: '咖啡饮品',
      kind: 'expense',
    );
    await repo.createCategory(name: '其他', kind: 'expense');
    final cmbId = await repo.createAccount(
      ledgerId: ledgerId,
      name: '招行信用卡',
      type: 'credit_card',
      bankName: '招商银行',
      cardLastFour: '6688',
    );
    await repo.createAccount(
      ledgerId: ledgerId,
      name: '微信零钱',
      type: 'wechat',
    );

    var fakeNow = DateTime(2026, 11, 29, 10, 0, 0);
    final container = ProviderContainer(
      overrides: [
        databaseProvider.overrideWithValue(db),
        repositoryProvider.overrideWithValue(repo),
        currentLedgerIdProvider.overrideWith((ref) => ledgerId),
      ],
    );

    final streamEvents = <int>[];
    final sub = repo.watchTransactionsWithCategoryAll(ledgerId: ledgerId).listen(
      (rows) => streamEvents.add(rows.length),
    );
    await Future<void>.delayed(const Duration(milliseconds: 20));

    final repository = AutoCaptureRepository(container, now: () => fakeNow);
    final bridge = AutoCaptureChannel.forTesting(
      container,
      repository: repository,
    );

    final initialStatsTick = container.read(statsRefreshProvider);
    final initialBudgetTick = container.read(budgetRefreshProvider);
    final initialCalendarTick = container.read(calendarRefreshProvider);
    final initialCounts =
        await container.read(countsForLedgerProvider(ledgerId).future);
    expect(initialCounts.txCount, 0);

    final ok1 = await invokeChannel('commitAutoTransaction', {
      'type': 'expense',
      'amount': 18.50,
      'merchant': '瑞幸咖啡',
      'categoryName': '餐饮',
      'accountName': '招商银行信用卡(6688)',
      'note': '瑞幸咖啡',
    });
    expect(ok1, isTrue);

    expect(container.read(statsRefreshProvider), initialStatsTick + 1);
    expect(container.read(budgetRefreshProvider), initialBudgetTick + 1);
    expect(container.read(calendarRefreshProvider), initialCalendarTick + 1);

    final updatedCounts =
        await container.read(countsForLedgerProvider(ledgerId).future);
    expect(updatedCounts.txCount, 1);

    final rowsAfterFirst = await (db.select(db.transactions)..where((t) => t.ledgerId.equals(ledgerId))).get();
    expect(rowsAfterFirst.length, 1);
    expect(rowsAfterFirst.first.amount, 18.50);
    expect(rowsAfterFirst.first.categoryId, coffeeId);
    expect(rowsAfterFirst.first.accountId, cmbId);
    expect(rowsAfterFirst.first.note, '瑞幸咖啡');
    expect(rowsAfterFirst.first.currencyCode, 'CNY');
    expect(rowsAfterFirst.first.nativeAmount, 18.50);
    expect(rowsAfterFirst.first.syncId, isNotNull);

    await Future<void>.delayed(const Duration(milliseconds: 30));
    expect(streamEvents.last, 1);

    // Within 10s: identical amount + note is deduplicated cleanly
    fakeNow = fakeNow.add(const Duration(seconds: 5));
    final okDup = await invokeChannel('commitAutoTransaction', {
      'type': 'expense',
      'amount': 18.50,
      'merchant': '瑞幸咖啡',
      'categoryName': '餐饮',
      'accountName': '招商银行信用卡(6688)',
      'note': '瑞幸咖啡',
    });
    expect(okDup, isTrue);
    expect((await (db.select(db.transactions)..where((t) => t.ledgerId.equals(ledgerId))).get()).length, 1);

    // After 10s window passes: new record is persisted
    fakeNow = fakeNow.add(const Duration(seconds: 7));
    final ok2 = await invokeChannel('commitAutoTransaction', {
      'type': 'expense',
      'amount': 18.50,
      'merchant': '瑞幸咖啡',
      'categoryName': '餐饮',
      'accountName': '招商银行信用卡(6688)',
      'note': '瑞幸咖啡',
    });
    expect(ok2, isTrue);
    expect((await (db.select(db.transactions)..where((t) => t.ledgerId.equals(ledgerId))).get()).length, 2);

    // Invalid amount returns false
    final invalidOk = await invokeChannel('commitAutoTransaction', {
      'type': 'expense',
      'amount': 0.0,
      'merchant': '无效',
    });
    expect(invalidOk, isFalse);

    await sub.cancel();
    bridge.dispose();
    container.dispose();
    await db.close();
  });

  test(
      'syncOnForeground consumes native dirty flag, triggers Drift stream + Riverpod refresh, and pushes metadata snapshot',
      () async {
    final db = BeeDatabase.forTesting(NativeDatabase.memory());
    final repo = LocalRepository(db);
    final ledgerId = await repo.createLedger(name: '主账本', currency: 'CNY');
    final parentId = await repo.createCategory(name: '居家', kind: 'expense');
    await repo.createSubCategory(parentId: parentId, name: '水电', kind: 'expense');
    await repo.createCategory(name: '餐饮', kind: 'expense');
    await repo.createCategory(name: '工资', kind: 'income');
    await repo.createAccount(ledgerId: ledgerId, name: '微信零钱', type: 'wechat');
    final hiddenAcctId =
        await repo.createAccount(ledgerId: ledgerId, name: '停用旧卡', type: 'debit_card');
    await repo.updateAccount(hiddenAcctId, hidden: true);

    final pushedCalls = <MethodCall>[];
    TestDefaultBinaryMessengerBinding.instance.defaultBinaryMessenger
        .setMockMethodCallHandler(
      const MethodChannel(AutoCaptureChannel.channelName),
      (MethodCall call) async {
        pushedCalls.add(call);
        return true;
      },
    );

    final container = ProviderContainer(
      overrides: [
        databaseProvider.overrideWithValue(db),
        repositoryProvider.overrideWithValue(repo),
        currentLedgerIdProvider.overrideWith((ref) => ledgerId),
      ],
    );

    // Subscribe to Drift transaction stream before external raw SQLite write.
    final streamCounts = <int>[];
    final sub = repo.watchTransactionsWithCategoryAll(ledgerId: ledgerId).listen(
      (rows) => streamCounts.add(rows.length),
    );
    await Future<void>.delayed(const Duration(milliseconds: 30));
    expect(streamCounts.last, 0);

    // Simulate NativeSqliteFallbackWriter inserting directly via SQLite (bypassing Drift DAO)
    // and setting flutter.has_pending_native_writes = true.
    await db.customStatement(
      "INSERT INTO transactions (ledger_id, type, amount, note, happened_at, sync_id, exclude_from_stats, exclude_from_budget, currency_code, native_amount) "
      "VALUES (?, 'expense', 32.0, '原生后台测试', strftime('%s', 'now'), 'native-sync-1', 0, 0, 'CNY', 32.0)",
      [ledgerId],
    );
    SharedPreferences.setMockInitialValues({
      'has_pending_native_writes': true,
    });
    // Ensure Drift stream has NOT noticed the raw SQLite insert yet.
    await Future<void>.delayed(const Duration(milliseconds: 30));
    expect(streamCounts.last, 0);

    final bridge = AutoCaptureChannel.forTesting(container);
    final beforeStatsTick = container.read(statsRefreshProvider);
    final beforeBudgetTick = container.read(budgetRefreshProvider);
    container.read(cachedTransactionsProvider.notifier).state = const [];

    final consumed = await bridge.syncOnForeground();
    expect(consumed, isTrue);

    final prefs = await SharedPreferences.getInstance();
    expect(prefs.getBool('has_pending_native_writes'), isFalse);
    expect(container.read(cachedTransactionsProvider), isNull);
    expect(container.read(statsRefreshProvider), beforeStatsTick + 1);
    expect(container.read(budgetRefreshProvider), beforeBudgetTick + 1);

    await Future<void>.delayed(const Duration(milliseconds: 50));
    expect(streamCounts.last, 1);

    // Verify metadata snapshot pushed to native contains only usable leaf categories & non-hidden accounts
    final metaCall = pushedCalls.where((c) => c.method == 'getMetadataSnapshot').single;
    final metaMap = Map<String, dynamic>.from(metaCall.arguments as Map);
    expect(metaMap['ledgerId'], ledgerId);
    expect(metaMap['expenseCategories'], containsAll(['水电', '餐饮']));
    expect(metaMap['expenseCategories'], isNot(contains('居家')));
    expect(metaMap['incomeCategories'], contains('工资'));
    expect(metaMap['accounts'], equals(['微信零钱']));

    // Also verify pull-style getMetadataSnapshot channel method returns the same structure
    TestDefaultBinaryMessengerBinding.instance.defaultBinaryMessenger
        .setMockMethodCallHandler(
      const MethodChannel(AutoCaptureChannel.channelName),
      null,
    );
    final pulled = await invokeChannel('getMetadataSnapshot', null);
    expect((pulled as Map)['accounts'], equals(['微信零钱']));

    // Second foreground sync without dirty flag returns false
    expect(await bridge.syncOnForeground(), isFalse);

    await sub.cancel();
    bridge.dispose();
    container.dispose();
    await db.close();
  });

  test('Phase 5 permission/settings/simulation channel helpers encode and decode payloads', () async {
    final recorded = <MethodCall>[];
    TestDefaultBinaryMessengerBinding.instance.defaultBinaryMessenger
        .setMockMethodCallHandler(
      const MethodChannel(AutoCaptureChannel.channelName),
      (MethodCall call) async {
        recorded.add(call);
        switch (call.method) {
          case 'checkPermissions':
            return <String, dynamic>{
              'accessibility': true,
              'notification': false,
              'overlay': true,
              'battery': false,
              'sms': true,
              'sdkInt': 36,
            };
          case 'openPermissionSetting':
            return true;
          case 'getSettings':
            return <String, dynamic>{
              'masterEnabled': false,
              'autoConfirmEnabled': false,
              'monitoredPackages': <String>['com.tencent.mm'],
              'customRules': <Map<String, dynamic>>[
                <String, dynamic>{
                  'id': 'pdd',
                  'name': '拼多多',
                  'packageName': 'com.xunmeng.pinduoduo',
                  'channel': 'both',
                  'keywords': <String>['付款成功'],
                  'amountRegex': r'实付([0-9]+\.[0-9]+)',
                  'merchantRegex': '',
                  'accountHint': '微信',
                  'enabled': true,
                },
              ],
            };
          case 'updateSettings':
            return true;
          case 'triggerTestOverlay':
            return true;
          default:
            return null;
        }
      },
    );
    addTearDown(() {
      TestDefaultBinaryMessengerBinding.instance.defaultBinaryMessenger
          .setMockMethodCallHandler(
        const MethodChannel(AutoCaptureChannel.channelName),
        null,
      );
    });

    final perms = await AutoCaptureChannel.checkPermissions();
    expect(perms.accessibility, isTrue);
    expect(perms.notification, isFalse);
    expect(perms.overlay, isTrue);
    expect(perms.battery, isFalse);
    expect(perms.sms, isTrue);
    expect(perms.sdkInt, 36);

    expect(
      await AutoCaptureChannel.openPermissionSetting(
        AutoCapturePermissionKind.accessibility,
      ),
      isTrue,
    );
    final settings = await AutoCaptureChannel.getSettings();
    expect(settings.masterEnabled, isFalse);
    expect(settings.autoConfirmEnabled, isFalse);
    expect(settings.monitoredPackages, equals(['com.tencent.mm']));
    expect(settings.customRules, hasLength(1));
    expect(settings.customRules.first.packageName, 'com.xunmeng.pinduoduo');
    expect(settings.customRules.first.channel, CustomCaptureChannel.both);

    expect(
      await AutoCaptureChannel.updateSettings(
        settings.copyWith(masterEnabled: true),
      ),
      isTrue,
    );
    final sentSettings = Map<String, dynamic>.from(recorded[3].arguments as Map);
    expect((sentSettings['customRules'] as List), hasLength(1));
    expect(await AutoCaptureChannel.triggerSimulatedPayment(), isTrue);

    expect(
      recorded.map((c) => c.method).toList(),
      equals([
        'checkPermissions',
        'openPermissionSetting',
        'getSettings',
        'updateSettings',
        'triggerTestOverlay',
      ]),
    );
    expect(
      Map<String, dynamic>.from(recorded[1].arguments as Map),
      equals({'permission': 'accessibility'}),
    );
    final simArgs = Map<String, dynamic>.from(recorded[4].arguments as Map);
    expect(simArgs['simulatePipeline'], isTrue);
    expect(simArgs['rawText'], contains('瑞幸咖啡'));
  });

  test('Phase 7.2 supports transfer AI parse, transfer + tag persistence, metadata tags, and new-editor deep link prefill',
      () async {
    final db = BeeDatabase.forTesting(NativeDatabase.memory());
    final repo = LocalRepository(db);
    final ledgerId = await repo.createLedger(name: '测试账本');
    await repo.createCategory(name: '餐饮', kind: 'expense');
    final wechatId = await repo.createAccount(
      ledgerId: ledgerId,
      name: '微信零钱',
      type: 'wechat',
      currency: 'CNY',
    );
    final cmbId = await repo.createAccount(
      ledgerId: ledgerId,
      name: '招行卡',
      type: 'credit_card',
      bankName: '招商银行',
      cardLastFour: '6688',
      currency: 'CNY',
    );
    final usdId = await repo.createAccount(
      ledgerId: ledgerId,
      name: '美元卡',
      type: 'credit_card',
      currency: 'USD',
    );
    await repo.createTag(name: '出差');
    SharedPreferences.setMockInitialValues({'smartBillingAutoTags': false});

    final container = ProviderContainer(
      overrides: [
        databaseProvider.overrideWithValue(db),
        repositoryProvider.overrideWithValue(repo),
        currentLedgerIdProvider.overrideWith((ref) => ledgerId),
      ],
    );
    final bridge = AutoCaptureChannel.forTesting(
      container,
      isAiConfigured: () async => true,
      customExtractor: ({required text, required ledgerId}) async => const [
        BillInfo(
          amount: 500.0,
          note: '卡内周转',
          type: BillType.transfer,
          fromAccount: '微信零钱',
          toAccount: '招商银行信用卡(6688)',
          tags: ['周转'],
        ),
      ],
    );

    final aiTransfer = await invokeChannel('parseRawPaymentText', {
      'rawText': '转出500元至招行6688',
      'packageName': 'com.tencent.mm',
    });
    expect(aiTransfer, {
      'type': 'transfer',
      'amount': 500.0,
      'merchant': '卡内周转',
      'categoryName': '转账',
      'accountName': '微信零钱',
      'toAccountName': '招商银行信用卡(6688)',
      'note': '卡内周转',
      'tags': ['周转'],
    });

    final committed = await invokeChannel('commitAutoTransaction', {
      'type': 'transfer',
      'amount': 500.0,
      'merchant': '微信 → 招行(6688)',
      'accountName': '微信',
      'toAccountName': '招商银行信用卡(6688)',
      'note': '零钱还款',
      'tags': ['出差', '还款'],
    });
    expect(committed, isTrue);

    // Cross-currency target should be ignored on transfer write
    await invokeChannel('commitAutoTransaction', {
      'type': 'transfer',
      'amount': 80.0,
      'merchant': '跨币种测试',
      'accountName': '微信',
      'toAccountName': '美元卡',
      'note': '跨币种测试',
    });

    final txs = await repo.getTransactionsByLedger(ledgerId);
    expect(txs, hasLength(2));
    final firstTx = txs.firstWhere((t) => t.amount == 500.0);
    expect(firstTx.type, 'transfer');
    expect(firstTx.accountId, wechatId);
    expect(firstTx.toAccountId, cmbId);
    final tagsForTx = await repo.getTagsForTransaction(firstTx.id);
    expect(tagsForTx.map((t) => t.name).toSet(), {'出差', '还款'});

    final crossTx = txs.firstWhere((t) => t.amount == 80.0);
    expect(crossTx.accountId, wechatId);
    expect(crossTx.toAccountId, isNull);
    expect(crossTx.toAccountId, isNot(usdId));

    final snap = await bridge.repository.buildMetadataSnapshot();
    expect(snap['tags'], containsAll(['出差', '还款']));
    expect(snap['autoTagsEnabled'], isFalse);

    // Verify beecount://new?... prefill resolution via AppLinkService
    final appLink = AppLinkService(container);
    AppLinkAction? navAction;
    AddTransactionParams? navParams;
    appLink.onNavigate = (action, {params}) {
      navAction = action;
      navParams = params;
    };
    final linkRes = await appLink.handleUrl(
      Uri.parse(
        'beecount://new?type=transfer&amount=500.00&note=${Uri.encodeComponent('零钱还款')}'
        '&account=${Uri.encodeComponent('微信')}'
        '&to_account=${Uri.encodeComponent('招商银行信用卡(6688)')}'
        '&tags=${Uri.encodeComponent('出差,新标签')}',
      ),
    );
    expect(linkRes.success, isTrue);
    expect(navAction, AppLinkAction.newTransaction);
    expect(navParams?.type, 'transfer');
    expect(navParams?.amount, 500.0);
    expect(navParams?.note, '零钱还款');
    expect(navParams?.accountId, wechatId);
    expect(navParams?.toAccountId, cmbId);
    expect(navParams?.tagIds, hasLength(2));

    // Legacy beecount://new?type=expense&category=12 stays numeric
    final legacyRes =
        await appLink.handleUrl(Uri.parse('beecount://new?type=expense&category=12'));
    expect(legacyRes.success, isTrue);
    expect(navParams?.categoryId, 12);
    expect(navParams?.amount, 0.0);

    appLink.dispose();
    bridge.dispose();
    container.dispose();
    await db.close();
  });

  test('中英文分类/账户同义词双模匹配与模拟测试语言适配', () async {
    final db = BeeDatabase.forTesting(NativeDatabase.memory());
    final repo = LocalRepository(db);
    final ledgerId = await repo.createLedger(name: 'Main', currency: 'CNY');
    final diningId = await repo.createCategory(name: '餐饮', kind: 'expense');
    final wechatId = await repo.createAccount(
      ledgerId: ledgerId,
      name: '微信零钱',
      type: 'wechat',
    );

    final container = ProviderContainer(
      overrides: [
        databaseProvider.overrideWithValue(db),
        repositoryProvider.overrideWithValue(repo),
        currentLedgerIdProvider.overrideWith((ref) => ledgerId),
      ],
    );
    final bridge = AutoCaptureChannel.forTesting(container);

    final ok = await invokeChannel('commitAutoTransaction', {
      'type': 'expense',
      'amount': 18.50,
      'merchant': 'Luckin Coffee',
      'categoryName': 'Dining',
      'accountName': 'WeChat',
      'note': 'Luckin Coffee',
    });
    expect(ok, isTrue);

    final txs = await repo.getTransactionsByLedger(ledgerId);
    expect(txs, hasLength(1));
    expect(txs.single.categoryId, diningId);
    expect(txs.single.accountId, wechatId);

    final recordedCalls = <MethodCall>[];
    TestDefaultBinaryMessengerBinding.instance.defaultBinaryMessenger
        .setMockMethodCallHandler(
      const MethodChannel(AutoCaptureChannel.channelName),
      (MethodCall call) async {
        recordedCalls.add(call);
        return true;
      },
    );
    addTearDown(() => TestDefaultBinaryMessengerBinding
        .instance.defaultBinaryMessenger
        .setMockMethodCallHandler(
            const MethodChannel(AutoCaptureChannel.channelName), null));

    await AutoCaptureChannel.triggerSimulatedPayment(
        locale: const Locale('en'));
    expect(
      (recordedCalls.last.arguments as Map)['rawText'],
      'WeChat Pay: Paid ¥18.50 to Luckin Coffee',
    );
    await AutoCaptureChannel.triggerSimulatedPayment(
        locale: const Locale('zh'));
    expect(
      (recordedCalls.last.arguments as Map)['rawText'],
      '微信支付：您已向瑞幸咖啡付款18.50元',
    );
    await AutoCaptureChannel.dismissTestOverlay();
    expect(recordedCalls.last.method, 'dismissOverlay');
    expect(recordedCalls.last.arguments, {'onlyTest': true});

    bridge.dispose();
    container.dispose();
    await db.close();
  });
}

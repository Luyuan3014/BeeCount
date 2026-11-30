import 'package:drift/drift.dart' as d;
import 'package:flutter/foundation.dart' show visibleForTesting;
import 'package:flutter_riverpod/flutter_riverpod.dart';
import 'package:shared_preferences/shared_preferences.dart';

import '../../data/db.dart';
import '../../data/repositories/base_repository.dart';
import '../../providers.dart';
import '../../providers/budget_providers.dart';
import '../../providers/calendar_providers.dart';
import '../../providers/home_startup_preview_provider.dart';
import '../../services/billing/category_matcher.dart';
import '../../services/billing/post_processor.dart';
import '../../services/data/tx_author_service.dart';
import '../../services/system/logger_service.dart';

class AutoCaptureRepository {
  static const String _tag = 'AutoCaptureRepo';
  static const String pendingNativeWritesPrefKey = 'has_pending_native_writes';
  static const Duration dedupWindow = Duration(seconds: 10);
  static const double _amountEpsilon = 0.0001;
  static const List<Set<String>> _categorySynonymGroups = [
    {'餐饮', '餐飲', 'dining', 'food'},
    {'交通', 'transport'},
    {'购物', '購物', 'shopping'},
    {'日用', '日用品', 'daily goods', 'daily'},
    {'娱乐', '娛樂', 'entertainment'},
    {'医疗', '醫療', 'medical'},
    {'通讯', '通訊', 'communication'},
    {'住房', 'housing'},
    {'服饰', '服飾', '服装', '服裝', 'clothing'},
    {'美容', 'beauty'},
    {'数码', '數碼', 'digital'},
    {'教育', 'education'},
    {'运动', '運動', 'sports'},
    {'快递', '快遞', 'express'},
    {'退款', 'refund'},
    {'收红包', '收紅包', 'receive red packet'},
    {'工资', '工資', 'salary'},
    {'报销', '報銷', 'reimbursement'},
    {'理财', '理財', 'investment'},
    {'其他', '其它', 'other', 'others', 'misc'},
  ];
  static final RegExp _cardSuffixRegex =
      RegExp(r'(?:尾号|[（(]|^|\D)(\d{4})(?:[)）]|\D|$)');

  final ProviderContainer _container;
  final DateTime Function() _now;

  AutoCaptureRepository(
    this._container, {
    DateTime Function()? now,
  }) : _now = now ?? DateTime.now;

  Future<bool> commitTransaction(
    Map<String, dynamic> rawArgs, {
    bool triggerSync = true,
  }) async {
    final rawAmount = (rawArgs['amount'] as num?)?.toDouble();
    if (rawAmount == null || !rawAmount.isFinite || rawAmount <= 0) {
      logger.warning(_tag, '跳过无效自动记账金额: ${rawArgs['amount']}');
      return false;
    }

    final amount = rawAmount.abs();
    final rawType = (rawArgs['type'] as String?)?.trim().toLowerCase();
    final type = switch (rawType) {
      'income' => 'income',
      'transfer' => 'transfer',
      _ => 'expense',
    };
    final merchant = (rawArgs['merchant'] as String?)?.trim() ?? '';
    final categoryName = (rawArgs['categoryName'] as String?)?.trim() ?? '';
    final accountName = _normalizeAccountPlaceholder(rawArgs['accountName'] as String?);
    final toAccountName = _normalizeAccountPlaceholder(rawArgs['toAccountName'] as String?);
    final tagNames = _extractTagNames(rawArgs['tags']);
    final rawNote = (rawArgs['note'] as String?)?.trim() ?? '';
    final effectiveNote = rawNote.isNotEmpty ? rawNote : merchant;
    final normalizedNote = effectiveNote.isEmpty ? null : effectiveNote;
    final happenedAt = _now();

    try {
      final repo = _container.read(repositoryProvider);
      final db = _container.read(databaseProvider);
      final ledgerId = await _resolveActiveLedgerId(repo);
      if (ledgerId == null) {
        logger.warning(_tag, '未找到可用账本，放弃自动落库');
        return false;
      }

      final isDup = await _isDuplicateWithinWindow(
        db: db,
        ledgerId: ledgerId,
        type: type,
        amount: amount,
        effectiveNote: effectiveNote,
        now: happenedAt,
      );
      if (isDup) {
        logger.info(
          _tag,
          '[DEDUP-DB] 10秒内存在相同交易，跳过重复入账: ledger=$ledgerId amount=$amount note="$effectiveNote"',
        );
        return true;
      }

      final int? categoryId;
      if (type == 'transfer') {
        categoryId = (await repo.getTransferCategory()).id;
      } else {
        categoryId = await _matchCategoryId(
          repo: repo,
          type: type,
          categoryName: categoryName,
          merchant: merchant,
          effectiveNote: effectiveNote,
        );
      }

      final ledger = await repo.getLedgerById(ledgerId);
      final ledgerBase =
          (ledger != null && ledger.currency.trim().isNotEmpty)
              ? ledger.currency.trim().toUpperCase()
              : 'CNY';

      final accountId = await _matchAccountId(
        repo: repo,
        type: type,
        accountName: accountName,
        ledgerBase: ledgerBase,
        allowDefaultFallback: type != 'transfer',
      );
      final fromAccountCurrency = accountId == null
          ? null
          : (await repo.getAccount(accountId))?.currency.trim().toUpperCase();
      final toAccountId = type == 'transfer'
          ? await _matchToAccountId(
              repo: repo,
              toAccountName: toAccountName,
              fromAccountId: accountId,
              expectedCurrency: fromAccountCurrency ?? ledgerBase,
            )
          : null;

      final txId = await repo.addTransaction(
        ledgerId: ledgerId,
        type: type,
        amount: amount,
        categoryId: categoryId,
        accountId: accountId,
        toAccountId: toAccountId,
        happenedAt: happenedAt,
        note: normalizedNote,
        currencyCode: fromAccountCurrency,
      );

      final tagsAttached = await _attachTagsToTransaction(
        repo: repo,
        transactionId: txId,
        tagNames: tagNames,
      );

      await TxAuthorService.markCreatedC(_container, txId);
      await refreshAfterTransactionChange(
        ledgerId: ledgerId,
        triggerSync: triggerSync,
        tagsChanged: tagsAttached,
      );

      logger.info(
        _tag,
        '自动记账落库成功: id=$txId ledger=$ledgerId type=$type amount=$amount catId=$categoryId acctId=$accountId toAcctId=$toAccountId tags=$tagNames',
      );
      return true;
    } catch (e, st) {
      logger.error(_tag, '自动记账前台落库失败', e, st);
      return false;
    }
  }

  Future<bool> consumePendingNativeWritesIfNeeded({
    bool triggerSync = true,
  }) async {
    try {
      final prefs = await SharedPreferences.getInstance();
      await prefs.reload();
      final hasPending = prefs.getBool(pendingNativeWritesPrefKey) ?? false;
      if (!hasPending) return false;

      await prefs.setBool(pendingNativeWritesPrefKey, false);

      final db = _container.read(databaseProvider);
      final repo = _container.read(repositoryProvider);
      final int fallbackLedgerId = _container.read(currentLedgerIdProvider);
      final int ledgerId = (await _resolveActiveLedgerId(repo)) ?? fallbackLedgerId;

      db.notifyUpdates({
        d.TableUpdate.onTable(db.transactions, kind: d.UpdateKind.insert),
        d.TableUpdate.onTable(db.tags, kind: d.UpdateKind.insert),
        d.TableUpdate.onTable(db.transactionTags, kind: d.UpdateKind.insert),
      });

      await refreshAfterTransactionChange(
        ledgerId: ledgerId,
        triggerSync: triggerSync,
        clearPreviewCache: true,
        tagsChanged: true,
      );

      logger.info(_tag, '已消化后台原生直写脏标记并刷新全局状态: ledger=$ledgerId');
      return true;
    } catch (e, st) {
      logger.error(_tag, '消化后台原生直写脏标记失败', e, st);
      return false;
    }
  }

  Future<void> refreshAfterTransactionChange({
    required int ledgerId,
    bool triggerSync = true,
    bool clearPreviewCache = false,
    bool tagsChanged = false,
  }) async {
    if (clearPreviewCache) {
      _container.read(homeStartupPreviewHandoffProvider).clear();
    }
    if (tagsChanged) {
      _container.read(tagListRefreshProvider.notifier).state++;
    }
    _container.read(cachedTransactionsProvider.notifier).state = null;
    _container.invalidate(countsForLedgerProvider(ledgerId));
    _container.read(statsRefreshProvider.notifier).state++;
    _container.read(budgetRefreshProvider.notifier).state++;
    _container.read(calendarRefreshProvider.notifier).state++;
    _container.read(syncStatusRefreshProvider.notifier).state++;
    _container.read(ledgerListRefreshProvider.notifier).state++;

    if (triggerSync) {
      try {
        await PostProcessor.syncC(_container, ledgerId: ledgerId);
      } catch (e, st) {
        logger.warning(_tag, '自动记账后触发同步失败: $e\n$st');
      }
    }
  }

  Future<Map<String, dynamic>> buildMetadataSnapshot() async {
    final repo = _container.read(repositoryProvider);
    final int fallbackLedgerId = _container.read(currentLedgerIdProvider);
    final int ledgerId = (await _resolveActiveLedgerId(repo)) ?? fallbackLedgerId;
    final expenseCats = await repo.getUsableCategories('expense');
    final incomeCats = await repo.getUsableCategories('income');
    final accounts = await repo.getAllAccounts();
    final tags = await repo.getAllTags();
    final prefs = await SharedPreferences.getInstance();
    final autoTagsEnabled = prefs.getBool('smartBillingAutoTags') ?? true;

    final tracksCloudChanges =
        _container.read(activeCloudConfigProvider).valueOrNull?.tracksBeeCountChanges ??
            false;

    return <String, dynamic>{
      'ledgerId': ledgerId,
      'expenseCategories': _uniqueNames(expenseCats.map((c) => c.name)),
      'incomeCategories': _uniqueNames(incomeCats.map((c) => c.name)),
      'accounts': _uniqueNames(
        accounts.where((a) => !a.hidden).map((a) => a.name),
      ),
      'tags': _uniqueNames(tags.map((t) => t.name)),
      'autoTagsEnabled': autoTagsEnabled,
      'tracksCloudChanges': tracksCloudChanges,
    };
  }

  Future<int?> _resolveActiveLedgerId(BaseRepository repo) async {
    var ledgerId = _container.read(currentLedgerIdProvider);
    if (ledgerId <= 0) {
      try {
        final prefs = await SharedPreferences.getInstance();
        final saved = prefs.getInt('current_ledger_id');
        if (saved != null && saved > 0) {
          ledgerId = saved;
          _container.read(currentLedgerIdProvider.notifier).state = saved;
        }
      } catch (_) {}
    }

    if (ledgerId > 0) {
      final current = await repo.getLedgerById(ledgerId);
      if (current != null) return current.id;
    }

    final all = await repo.getAllLedgers();
    if (all.isNotEmpty) {
      final firstId = all.first.id;
      _container.read(currentLedgerIdProvider.notifier).state = firstId;
      return firstId;
    }
    return null;
  }

  Future<bool> _isDuplicateWithinWindow({
    required BeeDatabase db,
    required int ledgerId,
    required String type,
    required double amount,
    required String effectiveNote,
    required DateTime now,
  }) async {
    final cutoff = now.subtract(dedupWindow);
    final recent = await (db.select(db.transactions)
          ..where((t) =>
              t.ledgerId.equals(ledgerId) &
              t.type.equals(type) &
              t.happenedAt.isBiggerOrEqualValue(cutoff)))
        .get();

    for (final row in recent) {
      if ((row.amount - amount).abs() < _amountEpsilon &&
          (row.note ?? '').trim() == effectiveNote) {
        return true;
      }
    }
    return false;
  }

  Future<int?> _matchCategoryId({
    required BaseRepository repo,
    required String type,
    required String categoryName,
    required String merchant,
    required String effectiveNote,
  }) async {
    final List<Category> usable = await repo.getUsableCategories(type);
    if (usable.isEmpty) return null;

    if (categoryName.isNotEmpty) {
      final target = categoryName.toLowerCase();
      for (final cat in usable) {
        if (cat.name.trim().toLowerCase() == target) {
          return cat.id;
        }
      }

      final List<Category> topLevel = await repo.getTopLevelCategories(type);
      for (final parent in topLevel) {
        if (parent.name.trim().toLowerCase() == target) {
          final children =
              usable.where((c) => c.parentId == parent.id).toList();
          if (children.isNotEmpty) {
            final child = CategoryMatcher.matchChild(
              parent: parent.name,
              children: children,
              note: effectiveNote,
              sourceText: merchant,
            );
            return (child ?? children.first).id;
          }
        }
      }

      for (final group in _categorySynonymGroups) {
        if (!group.contains(target)) continue;
        for (final cat in usable) {
          if (group.contains(cat.name.trim().toLowerCase())) {
            return cat.id;
          }
        }
        for (final parent in topLevel) {
          if (!group.contains(parent.name.trim().toLowerCase())) continue;
          final children =
              usable.where((c) => c.parentId == parent.id).toList();
          if (children.isNotEmpty) {
            final child = CategoryMatcher.matchChild(
              parent: parent.name,
              children: children,
              note: effectiveNote,
              sourceText: merchant,
            );
            return (child ?? children.first).id;
          }
        }
      }

      for (final cat in usable) {
        final name = cat.name.trim().toLowerCase();
        if (name.contains(target) || target.contains(name)) {
          return cat.id;
        }
      }
    }

    final smartId = CategoryMatcher.smartMatch(
      merchant: merchant,
      fullText: '$merchant $effectiveNote'.trim(),
      categories: usable,
    );
    if (smartId != null) return smartId;

    const fallbackKeywords = ['其他', 'other', '其它', '杂项', 'misc'];
    for (final keyword in fallbackKeywords) {
      for (final cat in usable) {
        if (cat.name.toLowerCase().contains(keyword)) {
          return cat.id;
        }
      }
    }
    return usable.last.id;
  }

  Future<int?> _matchAccountId({
    required BaseRepository repo,
    required String type,
    required String accountName,
    required String ledgerBase,
    bool allowDefaultFallback = true,
  }) async {
    final prefs = await SharedPreferences.getInstance();
    final enabled = prefs.getBool('account_feature_enabled') ?? true;
    if (!enabled) return null;

    final List<Account> allAccounts = await repo.getAllAccounts();
    final pool = allAccounts.where((a) => !a.hidden).toList(growable: false);
    if (pool.isEmpty) return null;

    if (accountName.isNotEmpty) {
      final matched = matchAccountByHint(pool, accountName);
      if (matched != null) return matched.id;
    }

    if (!allowDefaultFallback) return null;

    final defaultKey = type == 'income'
        ? 'default_income_account_id'
        : 'default_expense_account_id';
    final defaultId = prefs.getInt(defaultKey);
    if (defaultId != null) {
      for (final acc in pool) {
        if (acc.id == defaultId &&
            acc.currency.trim().toUpperCase() == ledgerBase) {
          return acc.id;
        }
      }
    }
    return null;
  }

  Future<int?> _matchToAccountId({
    required BaseRepository repo,
    required String toAccountName,
    required int? fromAccountId,
    required String expectedCurrency,
  }) async {
    if (toAccountName.isEmpty) return null;
    final prefs = await SharedPreferences.getInstance();
    final enabled = prefs.getBool('account_feature_enabled') ?? true;
    if (!enabled) return null;

    final allAccounts = await repo.getAllAccounts();
    final pool = allAccounts
        .where((a) =>
            !a.hidden &&
            a.id != fromAccountId &&
            a.currency.trim().toUpperCase() == expectedCurrency)
        .toList(growable: false);
    return matchAccountByHint(pool, toAccountName)?.id;
  }

  Future<List<int>> _resolveOrCreateTagIds(
    BaseRepository repo,
    List<String> tagNames,
  ) async {
    if (tagNames.isEmpty) return const <int>[];
    final existing = await repo.getAllTags();
    final byLower = <String, Tag>{
      for (final t in existing) t.name.trim().toLowerCase(): t,
    };
    final tagIds = <int>[];
    var createdAny = false;
    for (final name in tagNames) {
      final hit = byLower[name.toLowerCase()];
      if (hit != null) {
        if (!tagIds.contains(hit.id)) tagIds.add(hit.id);
        continue;
      }
      try {
        final newId = await repo.upsertTag(name: name);
        createdAny = true;
        if (!tagIds.contains(newId)) tagIds.add(newId);
      } catch (e) {
        logger.warning(_tag, '自动创建标签 "$name" 失败: $e');
      }
    }
    if (createdAny) {
      _container.read(tagListRefreshProvider.notifier).state++;
    }
    return tagIds;
  }

  Future<bool> _attachTagsToTransaction({
    required BaseRepository repo,
    required int transactionId,
    required List<String> tagNames,
  }) async {
    if (tagNames.isEmpty) return false;
    final tagIds = await _resolveOrCreateTagIds(repo, tagNames);
    if (tagIds.isEmpty) return false;
    await repo.updateTransactionTags(
      transactionId: transactionId,
      tagIds: tagIds,
    );
    return true;
  }

  /// Resolve human-readable overlay/deep-link hints into editor initial IDs.
  Future<({
    int? categoryId,
    int? accountId,
    int? toAccountId,
    List<int>? tagIds,
  })> resolveNewTransactionPrefill({
    required String type,
    String? categoryName,
    int? explicitCategoryId,
    String? accountName,
    String? toAccountName,
    List<String>? tagNames,
  }) async {
    final repo = _container.read(repositoryProvider);
    final ledgerId = await _resolveActiveLedgerId(repo);
    final ledger = ledgerId == null ? null : await repo.getLedgerById(ledgerId);
    final ledgerBase = (ledger != null && ledger.currency.trim().isNotEmpty)
        ? ledger.currency.trim().toUpperCase()
        : 'CNY';

    int? resolvedCategoryId = explicitCategoryId;
    final cleanCategory = categoryName?.trim() ?? '';
    if (resolvedCategoryId == null &&
        type != 'transfer' &&
        cleanCategory.isNotEmpty) {
      resolvedCategoryId = await _matchCategoryId(
        repo: repo,
        type: type == 'income' ? 'income' : 'expense',
        categoryName: cleanCategory,
        merchant: '',
        effectiveNote: '',
      );
    }

    final cleanAccount = _normalizeAccountPlaceholder(accountName);
    final cleanToAccount = _normalizeAccountPlaceholder(toAccountName);
    final allAccounts = await repo.getAllAccounts();
    final pool = allAccounts.where((a) => !a.hidden).toList(growable: false);
    final int? resolvedAccountId = cleanAccount.isEmpty
        ? null
        : matchAccountByHint(pool, cleanAccount)?.id;
    String expectedCurrency = ledgerBase;
    if (resolvedAccountId != null) {
      for (final acc in pool) {
        if (acc.id == resolvedAccountId && acc.currency.trim().isNotEmpty) {
          expectedCurrency = acc.currency.trim().toUpperCase();
          break;
        }
      }
    }
    final int? resolvedToAccountId =
        (type == 'transfer' && cleanToAccount.isNotEmpty)
            ? matchAccountByHint(
                pool
                    .where((a) =>
                        a.id != resolvedAccountId &&
                        a.currency.trim().toUpperCase() == expectedCurrency)
                    .toList(growable: false),
                cleanToAccount,
              )?.id
            : null;

    final cleanTags = _extractTagNames(tagNames);
    final List<int> resolvedTagIds = cleanTags.isEmpty
        ? const <int>[]
        : await _resolveOrCreateTagIds(repo, cleanTags);

    return (
      categoryId: resolvedCategoryId,
      accountId: resolvedAccountId,
      toAccountId: resolvedToAccountId,
      tagIds: resolvedTagIds.isEmpty ? null : resolvedTagIds,
    );
  }

  String _normalizeAccountPlaceholder(String? raw) {
    final clean = raw?.trim() ?? '';
    if (clean.isEmpty ||
        clean == '默认账户' ||
        clean == '預設帳戶' ||
        clean == 'Default Account' ||
        clean == '转入账户' ||
        clean == '轉入帳戶' ||
        clean == 'To account') {
      return '';
    }
    return clean;
  }

  List<String> _extractTagNames(dynamic raw) {
    if (raw is! Iterable) return const <String>[];
    final seen = <String>{};
    final out = <String>[];
    for (final item in raw) {
      if (item is! String) continue;
      final clean = item.trim();
      if (clean.isNotEmpty && seen.add(clean)) {
        out.add(clean);
      }
    }
    return out;
  }

  @visibleForTesting
  static Account? matchAccountByHint(List<Account> pool, String hint) {
    final target = hint.trim().toLowerCase();
    if (target.isEmpty || pool.isEmpty) return null;

    for (final acc in pool) {
      if (acc.name.trim().toLowerCase() == target) {
        return acc;
      }
    }

    final suffix = _cardSuffixRegex.firstMatch(hint)?.group(1);
    if (suffix != null) {
      final tailMatches =
          pool.where((a) => a.cardLastFour?.trim() == suffix).toList();
      if (tailMatches.isNotEmpty) {
        for (final acc in tailMatches) {
          final bank = acc.bankName?.trim().toLowerCase() ?? '';
          final name = acc.name.trim().toLowerCase();
          if ((bank.isNotEmpty && target.contains(bank)) ||
              (name.isNotEmpty && target.contains(name))) {
            return acc;
          }
        }
        return tailMatches.first;
      }
    }

    for (final acc in pool) {
      final name = acc.name.trim().toLowerCase();
      final bank = acc.bankName?.trim().toLowerCase() ?? '';
      if ((name.isNotEmpty && (name.contains(target) || target.contains(name))) ||
          (bank.isNotEmpty && (target.contains(bank) || bank.contains(target)))) {
        return acc;
      }
    }

    const aliasMap = <String, List<String>>{
      '微信': ['微信', 'wechat'],
      'wechat': ['微信', 'wechat'],
      '微信支付': ['微信', 'wechat'],
      '微信钱包': ['微信', 'wechat'],
      '零钱': ['微信', 'wechat'],
      '零钱通': ['微信', 'wechat'],
      '支付宝': ['支付宝', '支付寶', 'alipay'],
      '支付寶': ['支付宝', '支付寶', 'alipay'],
      'alipay': ['支付宝', '支付寶', 'alipay'],
      '余额宝': ['支付宝', 'alipay'],
      '花呗': ['支付宝', 'alipay', '花呗'],
      '花唄': ['支付宝', 'alipay', '花呗', '花唄'],
      'huabei': ['支付宝', 'alipay', '花呗', 'huabei'],
      '云闪付': ['云闪付', '雲閃付', '银联', 'unionpay'],
      '雲閃付': ['云闪付', '雲閃付', '银联', 'unionpay'],
      'unionpay': ['云闪付', '雲閃付', '银联', 'unionpay'],
      '现金': ['现金', '現金', 'cash'],
      '現金': ['现金', '現金', 'cash'],
      'cash': ['现金', '現金', 'cash'],
      '银行卡': ['银行卡', '銀行卡', 'bank card', 'debit_card'],
      '銀行卡': ['银行卡', '銀行卡', 'bank card', 'debit_card'],
      'bank card': ['银行卡', '銀行卡', 'bank card', 'debit_card'],
    };
    for (final entry in aliasMap.entries) {
      if (target.contains(entry.key)) {
        for (final alias in entry.value) {
          for (final acc in pool) {
            if (acc.name.toLowerCase().contains(alias) ||
                acc.type.toLowerCase().contains(alias)) {
              return acc;
            }
          }
        }
      }
    }

    if (target.contains('信用卡') || target.contains('credit card')) {
      for (final acc in pool) {
        if (acc.type.toLowerCase() == 'credit_card') return acc;
      }
    }
    if (target.contains('储蓄卡') ||
        target.contains('儲蓄卡') ||
        target.contains('借记卡') ||
        target.contains('debit card')) {
      for (final acc in pool) {
        if (acc.type.toLowerCase() == 'debit_card') return acc;
      }
    }
    return null;
  }

  List<String> _uniqueNames(Iterable<String> names) {
    final seen = <String>{};
    final result = <String>[];
    for (final name in names) {
      final clean = name.trim();
      if (clean.isNotEmpty && seen.add(clean)) {
        result.add(clean);
      }
    }
    return result;
  }
}

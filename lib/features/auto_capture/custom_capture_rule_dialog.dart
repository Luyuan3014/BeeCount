import 'package:beecount_ui/beecount_ui.dart';
import 'package:flutter/material.dart';

import '../../l10n/app_localizations.dart';
import 'auto_capture_channel.dart';

class CustomCaptureRuleDialog extends StatefulWidget {
  const CustomCaptureRuleDialog({super.key, this.existing});

  final CustomCaptureRule? existing;

  @override
  State<CustomCaptureRuleDialog> createState() =>
      _CustomCaptureRuleDialogState();
}

class _CustomCaptureRuleDialogState extends State<CustomCaptureRuleDialog> {
  static final RegExp _packagePattern =
      RegExp(r'^[a-zA-Z][a-zA-Z0-9_]*(\.[a-zA-Z0-9_]+)+$');

  late final TextEditingController _nameController;
  late final TextEditingController _packageController;
  late final TextEditingController _keywordsController;
  late final TextEditingController _amountRegexController;
  late final TextEditingController _merchantRegexController;
  late final TextEditingController _accountHintController;
  late CustomCaptureChannel _channel;
  String? _errorText;

  @override
  void initState() {
    super.initState();
    final existing = widget.existing;
    _nameController = TextEditingController(text: existing?.name ?? '');
    _packageController =
        TextEditingController(text: existing?.packageName ?? '');
    _keywordsController =
        TextEditingController(text: existing?.keywords.join(', ') ?? '');
    _amountRegexController =
        TextEditingController(text: existing?.amountRegex ?? '');
    _merchantRegexController =
        TextEditingController(text: existing?.merchantRegex ?? '');
    _accountHintController =
        TextEditingController(text: existing?.accountHint ?? '');
    _channel = existing?.channel ?? CustomCaptureChannel.both;
  }

  @override
  void dispose() {
    _nameController.dispose();
    _packageController.dispose();
    _keywordsController.dispose();
    _amountRegexController.dispose();
    _merchantRegexController.dispose();
    _accountHintController.dispose();
    super.dispose();
  }

  void _applyPreset({
    required String name,
    required String packageName,
    required CustomCaptureChannel channel,
    required String keywords,
    String amountRegex = '',
  }) {
    setState(() {
      _nameController.text = name;
      _packageController.text = packageName;
      _channel = channel;
      _keywordsController.text = keywords;
      _amountRegexController.text = amountRegex;
      _errorText = null;
    });
  }

  void _submit(AppLocalizations l) {
    final name = _nameController.text.trim();
    if (name.isEmpty) {
      setState(() => _errorText = l.autoCaptureRuleErrorName);
      return;
    }

    final pkg = _packageController.text.trim();
    final isWildcardNotif =
        _channel == CustomCaptureChannel.notification && pkg == '*';
    if (!isWildcardNotif && !_packagePattern.hasMatch(pkg)) {
      setState(() => _errorText = l.autoCaptureRuleErrorPackage);
      return;
    }

    final keywords = _keywordsController.text
        .split(RegExp(r'[,，\n]'))
        .map((e) => e.trim())
        .where((e) => e.isNotEmpty)
        .toSet()
        .toList(growable: false);
    if (pkg == '*' && keywords.isEmpty) {
      setState(() => _errorText = l.autoCaptureRuleErrorWildcardKeywords);
      return;
    }

    final amountRegex = _amountRegexController.text.trim();
    final merchantRegex = _merchantRegexController.text.trim();
    try {
      if (amountRegex.isNotEmpty) RegExp(amountRegex);
      if (merchantRegex.isNotEmpty) RegExp(merchantRegex);
    } on FormatException {
      setState(() => _errorText = l.autoCaptureRuleErrorRegex);
      return;
    }

    Navigator.of(context).pop(
      CustomCaptureRule(
        id: widget.existing?.id ??
            'rule_${DateTime.now().microsecondsSinceEpoch}',
        name: name,
        packageName: pkg,
        channel: _channel,
        keywords: keywords,
        amountRegex: amountRegex,
        merchantRegex: merchantRegex,
        accountHint: _accountHintController.text.trim(),
        enabled: widget.existing?.enabled ?? true,
      ),
    );
  }

  @override
  Widget build(BuildContext context) {
    final l = AppLocalizations.of(context);
    final theme = Theme.of(context);
    final cards = BeeCardTheme.of(context);
    final isEdit = widget.existing != null;

    return BeeDialog(
      title: Text(isEdit ? l.autoCaptureEditRule : l.autoCaptureAddRule),
      content: Column(
        crossAxisAlignment: CrossAxisAlignment.stretch,
        mainAxisSize: MainAxisSize.min,
        children: [
          if (!isEdit) ...[
            Text(
              l.autoCaptureRulePresets,
              style: TextStyle(fontSize: 11, color: theme.hintColor),
            ),
            const SizedBox(height: 6),
            Wrap(
              spacing: 6,
              runSpacing: 6,
              children: [
                ActionChip(
                  key: const ValueKey('auto-capture-preset-pdd'),
                  label: Text(l.autoCapturePresetPdd,
                      style: const TextStyle(fontSize: 11)),
                  visualDensity: VisualDensity.compact,
                  onPressed: () => _applyPreset(
                    name: l.autoCapturePresetPdd,
                    packageName: 'com.xunmeng.pinduoduo',
                    channel: CustomCaptureChannel.both,
                    keywords: '付款成功, 支付成功',
                    amountRegex: r'实付[¥￥]?([0-9]+\.[0-9]+)',
                  ),
                ),
                ActionChip(
                  key: const ValueKey('auto-capture-preset-taobao'),
                  label: Text(l.autoCapturePresetTaobao,
                      style: const TextStyle(fontSize: 11)),
                  visualDensity: VisualDensity.compact,
                  onPressed: () => _applyPreset(
                    name: l.autoCapturePresetTaobao,
                    packageName: 'com.taobao.taobao',
                    channel: CustomCaptureChannel.both,
                    keywords: '付款成功, 支付成功',
                  ),
                ),
                ActionChip(
                  key: const ValueKey('auto-capture-preset-didi'),
                  label: Text(l.autoCapturePresetDidi,
                      style: const TextStyle(fontSize: 11)),
                  visualDensity: VisualDensity.compact,
                  onPressed: () => _applyPreset(
                    name: l.autoCapturePresetDidi,
                    packageName: 'com.sdu.didi.psnger',
                    channel: CustomCaptureChannel.both,
                    keywords: '支付成功, 行程已结束并扣款',
                  ),
                ),
                ActionChip(
                  key: const ValueKey('auto-capture-preset-bank'),
                  label: Text(l.autoCapturePresetBankNotif,
                      style: const TextStyle(fontSize: 11)),
                  visualDensity: VisualDensity.compact,
                  onPressed: () => _applyPreset(
                    name: l.autoCapturePresetBankNotif,
                    packageName: '*',
                    channel: CustomCaptureChannel.notification,
                    keywords: '消费, 支出, 扣款',
                  ),
                ),
              ],
            ),
            const SizedBox(height: 10),
          ],
          _field(
            context,
            label: l.autoCaptureRuleName,
            hint: l.autoCaptureRuleNameHint,
            controller: _nameController,
            fieldKey: const ValueKey('auto-capture-rule-name-input'),
          ),
          const SizedBox(height: 10),
          _field(
            context,
            label: l.autoCaptureRulePackage,
            hint: l.autoCaptureRulePackageHint,
            controller: _packageController,
            fieldKey: const ValueKey('auto-capture-rule-package-input'),
          ),
          const SizedBox(height: 10),
          Text(
            l.autoCaptureRuleChannel,
            style: TextStyle(fontSize: 11, color: theme.hintColor),
          ),
          const SizedBox(height: 6),
          Wrap(
            spacing: 6,
            runSpacing: 6,
            children: [
              for (final ch in CustomCaptureChannel.values)
                ChoiceChip(
                  key: ValueKey('auto-capture-rule-channel-${ch.wireName}'),
                  label: Text(
                    switch (ch) {
                      CustomCaptureChannel.accessibility =>
                        l.autoCaptureChannelAccessibility,
                      CustomCaptureChannel.notification =>
                        l.autoCaptureChannelNotification,
                      CustomCaptureChannel.both => l.autoCaptureChannelBoth,
                    },
                    style: const TextStyle(fontSize: 12),
                  ),
                  selected: _channel == ch,
                  onSelected: (_) => setState(() => _channel = ch),
                ),
            ],
          ),
          const SizedBox(height: 10),
          _field(
            context,
            label: l.autoCaptureRuleKeywords,
            hint: l.autoCaptureRuleKeywordsHint,
            controller: _keywordsController,
            fieldKey: const ValueKey('auto-capture-rule-keywords-input'),
          ),
          const SizedBox(height: 10),
          _field(
            context,
            label: l.autoCaptureRuleAmountRegex,
            hint: l.autoCaptureRuleAmountRegexHint,
            controller: _amountRegexController,
            fieldKey: const ValueKey('auto-capture-rule-amount-regex-input'),
          ),
          const SizedBox(height: 10),
          _field(
            context,
            label: l.autoCaptureRuleMerchantRegex,
            hint: l.autoCaptureRuleMerchantRegexHint,
            controller: _merchantRegexController,
            fieldKey: const ValueKey('auto-capture-rule-merchant-regex-input'),
          ),
          const SizedBox(height: 10),
          _field(
            context,
            label: l.autoCaptureRuleAccountHint,
            hint: l.autoCaptureRuleAccountHintPlaceholder,
            controller: _accountHintController,
            fieldKey: const ValueKey('auto-capture-rule-account-input'),
          ),
          if (_errorText != null) ...[
            const SizedBox(height: 10),
            Container(
              padding: const EdgeInsets.symmetric(horizontal: 10, vertical: 8),
              decoration: BoxDecoration(
                color: cards.soft,
                borderRadius: BorderRadius.circular(10),
              ),
              child: Text(
                _errorText!,
                style: TextStyle(fontSize: 12, color: theme.colorScheme.error),
              ),
            ),
          ],
        ],
      ),
      actions: [
        TextButton(
          onPressed: () => Navigator.of(context).pop(),
          child: Text(l.commonCancel),
        ),
        FilledButton(
          key: const ValueKey('auto-capture-rule-save-btn'),
          onPressed: () => _submit(l),
          child: Text(l.commonSave),
        ),
      ],
    );
  }

  Widget _field(
    BuildContext context, {
    required String label,
    required String hint,
    required TextEditingController controller,
    required Key fieldKey,
  }) {
    final theme = Theme.of(context);
    final cards = BeeCardTheme.of(context);
    return Column(
      crossAxisAlignment: CrossAxisAlignment.stretch,
      children: [
        Text(label, style: TextStyle(fontSize: 11, color: theme.hintColor)),
        const SizedBox(height: 4),
        TextField(
          key: fieldKey,
          controller: controller,
          style: const TextStyle(fontSize: 13),
          decoration: InputDecoration(
            hintText: hint,
            isDense: true,
            filled: true,
            fillColor: cards.soft,
            contentPadding:
                const EdgeInsets.symmetric(horizontal: 12, vertical: 10),
            enabledBorder: OutlineInputBorder(
              borderRadius: BorderRadius.circular(12),
              borderSide: BorderSide.none,
            ),
            focusedBorder: OutlineInputBorder(
              borderRadius: BorderRadius.circular(12),
              borderSide:
                  BorderSide(color: theme.colorScheme.primary, width: 1.2),
            ),
          ),
        ),
      ],
    );
  }
}

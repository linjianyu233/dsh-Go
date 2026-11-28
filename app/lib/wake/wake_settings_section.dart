import 'package:flutter/material.dart';
import 'package:flutter_riverpod/flutter_riverpod.dart';

import '../state/android_features.dart';
import '../ui/settings/settings_widgets.dart';
import 'wake_session.dart';
import 'wake_state.dart';
import 'wake_word.dart';

/// 语音唤醒 in 设置 › 语音: the switch, the words, and the reset of its own
/// conversation. Android only for now (the KWS model and the service are).
class WakeSettingsSection extends ConsumerStatefulWidget {
  const WakeSettingsSection({super.key});

  @override
  ConsumerState<WakeSettingsSection> createState() => _WakeSettingsSectionState();
}

class _WakeSettingsSectionState extends ConsumerState<WakeSettingsSection> {
  WakeSettings? _settings;
  bool _busy = false;

  @override
  void initState() {
    super.initState();
    _load();
  }

  Future<void> _load() async {
    try {
      final settings = await WakeWord.instance.read();
      if (mounted) setState(() => _settings = settings);
    } catch (_) {
      // The native side is not there (desktop/widget tests): the section stays off.
    }
  }

  Future<void> _toggle(bool on) async {
    if (_busy) return;
    setState(() => _busy = true);
    try {
      var next = await WakeWord.instance.apply(enabled: on);
      if (on && !next.permission) {
        await WakeWord.instance.requestMicPermission();
        await Future<void>.delayed(const Duration(milliseconds: 600));
        next = await WakeWord.instance.read();
      }
      if (mounted) setState(() => _settings = next);
      if (on && !next.permission && mounted) {
        _tell('需要麦克风权限，请在系统设置里允许录音。');
      }
    } finally {
      if (mounted) setState(() => _busy = false);
    }
  }

  Future<void> _editWords() async {
    final controller = TextEditingController(text: (_settings?.words ?? const <String>['贝贝大王']).join('\n'));
    final words = await showDialog<List<String>>(
      context: context,
      builder: (dialog) => AlertDialog(
        title: const Text('唤醒词'),
        content: TextField(
          controller: controller,
          maxLines: 6,
          decoration: const InputDecoration(hintText: '每行一个，例如：贝贝大王'),
        ),
        actions: [
          TextButton(onPressed: () => Navigator.pop(dialog), child: const Text('取消')),
          FilledButton(
            onPressed: () => Navigator.pop(dialog, controller.text.split('\n')),
            child: const Text('保存'),
          ),
        ],
      ),
    );
    controller.dispose();
    if (words == null || !mounted) return;
    setState(() => _busy = true);
    try {
      final next = await WakeWord.instance.apply(words: words);
      if (mounted) setState(() => _settings = next);
    } finally {
      if (mounted) setState(() => _busy = false);
    }
  }

  Future<void> _reset() async {
    await WakeSession.reset(ref);
    if (mounted) _tell('下次唤醒会新建「语音助手」会话，旧的保留在会话列表里。');
  }

  Future<void> _systemSettings() async {
    await WakeWord.instance.openAppSettings();
  }

  void _tell(String text) {
    ScaffoldMessenger.of(context).showSnackBar(SnackBar(content: Text(text)));
  }

  @override
  Widget build(BuildContext context) {
    if (ref.watch(operatingSystemProvider) != 'android') return const SizedBox.shrink();
    final settings = _settings;
    final words = settings?.words ?? const <String>['贝贝大王'];
    final status = settings == null
        ? '读取中…'
        : settings.enabled
        ? (settings.running ? '后台监听中' : '已开启，等待服务')
        : '关闭';
    return SettingsSection(
      title: '语音唤醒',
      footer: const Text('本地离线识别，音频不出手机。HyperOS 需在应用信息里把省电策略设为「无限制」、允许自启动和锁屏显示；升级 APK 后锁屏显示会被重置。'),
      children: [
        SettingsTile(
          title: '开启语音唤醒',
          subtitle: status,
          trailing: Switch(value: settings?.enabled ?? false, onChanged: _busy ? null : _toggle),
          onTap: _busy ? null : () => _toggle(!(settings?.enabled ?? false)),
        ),
        SettingsTile(
          title: '唤醒词',
          subtitle: words.join('、'),
          onTap: _busy ? null : _editWords,
        ),
        SettingsTile(
          title: '重置语音会话',
          subtitle: '下次唤醒新建对话，旧的保留',
          onTap: _busy ? null : _reset,
        ),
        SettingsTile(
          title: '系统权限设置',
          subtitle: '省电策略、自启动、锁屏显示',
          onTap: _busy ? null : _systemSettings,
        ),
      ],
    );
  }
}

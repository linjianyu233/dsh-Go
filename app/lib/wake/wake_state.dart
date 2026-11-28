import 'package:flutter/foundation.dart';

/// A wake the UI has not opened a call for yet. Bumped by the KWS hit (or the
/// launch intent) and consumed exactly once by the home shell.
final ValueNotifier<int> wakePending = ValueNotifier<int>(0);

/// When that wake happened: an old one is dropped instead of opening a call
/// long after the fact.
DateTime? wakePendingSince;

/// The dedicated conversation every wake talks in.
const String voiceSessionTitle = '语音助手';

/// The conversation of a call that ended only because the app went to the
/// background (a phone task does that); the home shell reopens its call when the
/// app comes back.
final ValueNotifier<String?> interruptedCallSession = ValueNotifier<String?>(null);

/// SharedPreferences key prefix: one voice session per Host.
const String wakeSessionPrefix = 'session_id.';

class WakeSettings {
  const WakeSettings({
    required this.enabled,
    required this.words,
    this.running = false,
    this.permission = false,
    this.failure,
  });

  final bool enabled;
  final List<String> words;
  final bool running;
  final bool permission;
  final String? failure;

  static WakeSettings fromMap(Map<Object?, Object?> map) => WakeSettings(
    enabled: map['enabled'] == true,
    words: (map['words'] as List?)?.whereType<String>().toList(growable: false) ?? const <String>['贝贝大王'],
    running: map['running'] == true,
    permission: map['permission'] == true,
    failure: map['failure'] as String?,
  );
}

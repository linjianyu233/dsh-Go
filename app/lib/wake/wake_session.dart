import 'package:dsh_client/dsh_client.dart';
import 'package:flutter_riverpod/flutter_riverpod.dart';
import 'package:shared_preferences/shared_preferences.dart';

import '../state/connection_state.dart';
import '../state/hosts_state.dart';
import '../state/sessions_state.dart';
import 'wake_state.dart';

/// The conversation a wake talks in: one per Host, kept in the sessions list
/// like any other, and reused until the person resets it.
class WakeSession {
  WakeSession._();

  static String _key(HostRef host) => '$wakeSessionPrefix${host.encode()}';

  /// The stored voice session when it still exists, else a new one named
  /// [voiceSessionTitle]; null while there is no Host connection to create it on.
  static Future<String?> ensure(WidgetRef ref) async {
    if (ref.read(activeConnectionProvider).value == null) return null;
    final host = ref.read(activeHostProvider);
    final prefs = await SharedPreferences.getInstance();
    final stored = prefs.getString(_key(host));

    List<SessionSummary>? sessions;
    try {
      sessions = await ref.read(sessionsProvider.future);
    } catch (_) {
      sessions = null;
    }
    if (stored != null && (sessions?.any((s) => s.sessionId == stored) ?? true)) {
      ref.read(currentSessionProvider.notifier).select(stored);
      return stored;
    }

    try {
      final created = await ref.read(sessionsProvider.notifier).create();
      try {
        await ref.read(sessionsProvider.notifier).rename(created, voiceSessionTitle);
      } catch (_) {
        // The name is a nicety; the id is what the call needs.
      }
      await prefs.setString(_key(host), created);
      ref.read(currentSessionProvider.notifier).select(created);
      return created;
    } catch (_) {
      return null;
    }
  }

  /// Next wake creates a new conversation; the old one stays in the list.
  static Future<void> reset(WidgetRef ref) async {
    final host = ref.read(activeHostProvider);
    final prefs = await SharedPreferences.getInstance();
    await prefs.remove(_key(host));
  }
}

import 'dart:async';
import 'dart:io';

import 'package:flutter/foundation.dart';
import 'package:flutter/services.dart';

import 'wake_state.dart';
import 'wake_word_worker.dart';

/// Owns the always-on wake word: the native service that holds the microphone,
/// the KWS isolate that listens to it, and the wake that asks the UI for a call.
///
/// It lives outside the widget tree on purpose: the same engine runs without an
/// Activity (the service created it), and the KWS must work there too.
class WakeWord {
  WakeWord._();

  static final WakeWord instance = WakeWord._();
  static const MethodChannel _methods = MethodChannel('dsh/wake');
  static const EventChannel _pcm = EventChannel('dsh/wake/pcm');
  static const List<String> _models = <String>['encoder.onnx', 'decoder.onnx', 'joiner.onnx', 'tokens.txt'];

  StreamSubscription<dynamic>? _frames;
  WakeWordWorker? _worker;
  WakeSettings? _settings;
  DateTime _lastHit = DateTime.fromMillisecondsSinceEpoch(0);
  bool _starting = false;
  bool _bound = false;

  WakeSettings? get settings => _settings;

  void _bind() {
    if (_bound) return;
    _bound = true;
    _methods.setMethodCallHandler((call) async {
      switch (call.method) {
        case 'wake':
          onWakeIntent();
        case 'status':
          debugPrint('wake status: ${call.arguments}');
      }
      return null;
    });
  }

  Future<WakeSettings> read() async {
    _bind();
    final raw = await _methods.invokeMethod<Map<Object?, Object?>>('settings');
    return _settings = WakeSettings.fromMap(raw ?? const <Object?, Object?>{});
  }

  /// Called once from `main()`: no UI, no frame required.
  Future<void> bootstrap() async {
    _bind();
    final current = await read();
    if (current.enabled) await _start(current);
  }

  /// The settings page's only entry point: persist, then start/stop/restart.
  Future<WakeSettings> apply({bool? enabled, List<String>? words}) async {
    final before = _settings ?? await read();
    final nextEnabled = enabled ?? before.enabled;
    final nextWords = _normalize(words ?? before.words);
    var next = WakeSettings.fromMap(
      await _methods.invokeMethod<Map<Object?, Object?>>('setSettings', <String, Object?>{
            'enabled': nextEnabled,
            'words': nextWords,
          }) ??
          const <Object?, Object?>{},
    );
    _settings = next;
    if (nextEnabled) {
      await _start(next);
      next = await read();
      _settings = next;
    } else {
      await _stop();
    }
    return next;
  }

  Future<void> requestMicPermission() async {
    _bind();
    await _methods.invokeMethod('requestPermission');
  }

  Future<void> openAppSettings() async {
    _bind();
    await _methods.invokeMethod('openAppSettings');
  }

  Future<void> _start(WakeSettings current) async {
    if (_starting) return;
    _starting = true;
    try {
      final dir = await _modelDir();
      final keywords = await _keywords(dir, current.words);
      await _methods.invokeMethod('start');
      await _frames?.cancel();
      _frames = _pcm.receiveBroadcastStream().listen(
        _onFrame,
        onError: (Object error) => debugPrint('wake pcm: $error'),
      );
      _worker?.stop();
      _worker = await WakeWordWorker.start(
        modelDir: dir,
        keywords: keywords,
        onHit: _onHit,
        onError: (error) => debugPrint('wake kws: $error'),
      );
      await _methods.invokeMethod('listening', <String, Object?>{'on': true});
      await _methods.invokeMethod('ready');
      debugPrint('wake kws ready');
    } catch (error) {
      debugPrint('wake start: $error');
    } finally {
      _starting = false;
    }
  }

  Future<void> _stop() async {
    try {
      await _methods.invokeMethod('listening', <String, Object?>{'on': false});
    } catch (_) {}
    await _frames?.cancel();
    _frames = null;
    _worker?.stop();
    _worker = null;
    await _methods.invokeMethod('stop');
  }

  int _frameCount = 0;

  void _onFrame(dynamic frame) {
    if (frame is Uint8List) {
      _frameCount++;
      if (_frameCount == 1 || _frameCount % 500 == 0) debugPrint('wake pcm frames=$_frameCount');
      _worker?.feed(frame);
    } else if (frame is String && frame == 'reset') {
      _worker?.reset();
    }
  }

  void _onHit(String keyword) {
    final now = DateTime.now();
    if (now.difference(_lastHit) < const Duration(milliseconds: 1500)) return;
    _lastHit = now;
    debugPrint('wake hit: $keyword');
    wakePending.value++;
    unawaited(_methods.invokeMethod('wake'));
  }

  /// The service's launch intent comes back through the plugin; the hit that
  /// caused it is already pending, so only an unexpected one counts.
  void onWakeIntent() {
    if (DateTime.now().difference(_lastHit) < const Duration(seconds: 6)) return;
    wakePending.value++;
  }

  Future<String> _modelDir() async {
    final path = await _methods.invokeMethod<String>('modelDir');
    if (path == null || path.isEmpty) throw StateError('no wake model directory');
    final directory = Directory(path);
    await directory.create(recursive: true);
    for (final name in _models) {
      final file = File('${directory.path}/$name');
      if (await file.exists() && await file.length() > 512) continue;
      final data = await rootBundle.load('assets/kws/$name');
      await file.writeAsBytes(
        data.buffer.asUint8List(data.offsetInBytes, data.lengthInBytes),
        flush: true,
      );
    }
    return directory.path;
  }

  Future<String> _keywords(String directory, List<String> words) async {
    final result = await _methods.invokeMethod<Map<Object?, Object?>>(
      'keywords',
      <String, Object?>{'words': words},
    );
    final text = (result?['text'] as String?) ?? '';
    final failed = (result?['failed'] as List?)?.whereType<String>().toList() ?? const <String>[];
    if (failed.isNotEmpty) debugPrint('wake words skipped: $failed');
    await File('$directory/keywords.txt').writeAsString(text, flush: true);
    return text;
  }

  static List<String> _normalize(List<String> words) {
    final kept = <String>[];
    for (final raw in words) {
      final word = raw.trim();
      if (word.isEmpty || kept.contains(word)) continue;
      kept.add(word);
      if (kept.length >= 8) break;
    }
    return kept.isEmpty ? const <String>['贝贝大王'] : kept;
  }
}

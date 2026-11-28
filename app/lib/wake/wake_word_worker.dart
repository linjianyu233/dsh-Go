import 'dart:async';
import 'dart:isolate';
import 'dart:typed_data';

import 'package:sherpa_onnx/sherpa_onnx.dart' as sherpa;

/// The KWS model, in its own isolate: 20 ms PCM16 frames in, a hit out.
///
/// Same shape as the streaming ASR worker in `voice/streaming_asr.dart`: the
/// main isolate forwards frames and never touches the native spotter.
class WakeWordWorker {
  WakeWordWorker._(this._out, this._isolate);

  final SendPort _out;
  final Isolate _isolate;

  void feed(Uint8List pcm) => _out.send(pcm);

  /// The capture went quiet; drop the streaming decoder state.
  void reset() => _out.send('reset');

  void stop() {
    _out.send(const <Object>['stop']);
    _isolate.kill(priority: Isolate.immediate);
  }

  static Future<WakeWordWorker> start({
    required String modelDir,
    required String keywords,
    required void Function(String keyword) onHit,
    required void Function(String error) onError,
  }) async {
    final inbox = ReceivePort();
    final isolate = await Isolate.spawn(
      _entry,
      <Object>[inbox.sendPort, modelDir, keywords],
      debugName: 'dsh-wake-kws',
    );
    final port = Completer<SendPort>();
    final ready = Completer<void>();
    inbox.listen((message) {
      if (message is SendPort) {
        if (!port.isCompleted) port.complete(message);
        return;
      }
      if (message is! List || message.isEmpty) return;
      switch (message[0]) {
        case 'ready':
          if (!ready.isCompleted) ready.complete();
        case 'hit':
          onHit('${message[1]}');
        case 'error':
          final text = '${message[1]}';
          if (!ready.isCompleted) {
            ready.completeError(text);
          } else {
            onError(text);
          }
      }
    });
    final out = await port.future.timeout(const Duration(seconds: 10));
    try {
      await ready.future.timeout(const Duration(seconds: 25));
    } catch (_) {
      isolate.kill(priority: Isolate.immediate);
      rethrow;
    }
    return WakeWordWorker._(out, isolate);
  }
}

void _entry(List<Object> args) {
  final out = args[0] as SendPort;
  final modelDir = args[1] as String;
  final keywords = args[2] as String;
  final inbox = ReceivePort();
  out.send(inbox.sendPort);

  sherpa.KeywordSpotter? spotter;
  sherpa.OnlineStream? stream;
  try {
    sherpa.initBindings();
    spotter = sherpa.KeywordSpotter(
      sherpa.KeywordSpotterConfig(
        feat: const sherpa.FeatureConfig(sampleRate: 16000, featureDim: 80),
        model: sherpa.OnlineModelConfig(
          transducer: sherpa.OnlineTransducerModelConfig(
            encoder: '$modelDir/encoder.onnx',
            decoder: '$modelDir/decoder.onnx',
            joiner: '$modelDir/joiner.onnx',
          ),
          tokens: '$modelDir/tokens.txt',
          numThreads: 1,
          provider: 'cpu',
          debug: false,
        ),
        keywordsFile: '$modelDir/keywords.txt',
        keywordsScore: 1.8,
        keywordsThreshold: 0.10,
        maxActivePaths: 4,
        numTrailingBlanks: 1,
      ),
    );
    stream = spotter.createStream(keywords: keywords);
    out.send(const <Object>['ready']);
  } catch (error) {
    out.send(<Object>['error', '$error']);
    return;
  }

  inbox.listen((message) {
    if (message is Uint8List && spotter != null && stream != null) {
      try {
        stream!.acceptWaveform(samples: _float32(message), sampleRate: 16000);
        while (spotter!.isReady(stream!)) {
          spotter!.decode(stream!);
        }
        final result = spotter!.getResult(stream!);
        if (result.keyword.isNotEmpty) {
          spotter!.reset(stream!);
          out.send(<Object>['hit', result.keyword]);
        }
      } catch (error) {
        out.send(<Object>['error', '$error']);
      }
    } else if (message is String && message == 'reset') {
      if (spotter != null && stream != null) spotter!.reset(stream!);
    } else if (message is List && message.isNotEmpty && message[0] == 'stop') {
      spotter?.free();
      spotter = null;
      stream = null;
    }
  });
}

Float32List _float32(Uint8List pcm) {
  final count = pcm.lengthInBytes ~/ 2;
  final samples = Float32List(count);
  final data = ByteData.sublistView(pcm);
  for (var i = 0; i < count; i++) {
    samples[i] = data.getInt16(i * 2, Endian.little) / 32768.0;
  }
  return samples;
}

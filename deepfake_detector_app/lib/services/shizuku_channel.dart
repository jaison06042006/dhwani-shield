import 'dart:async';

import 'package:flutter/services.dart';

import '../models/detection_result.dart';

class ShizukuChannelService {
  static const String channelName = 'deepfake/shizuku';
  static const MethodChannel _channel = MethodChannel(channelName);

  final _shizukuStateController = StreamController<ShizukuState>.broadcast();
  final _modelStateController = StreamController<ModelState>.broadcast();
  final _autoMonitorController = StreamController<AutoMonitorState>.broadcast();
  final _serviceBoundController =
      StreamController<({bool bound, int? serviceUid, String message})>.broadcast();
  final _streamStatusController = StreamController<StreamStatusEvent>.broadcast();
  final _predictionController = StreamController<DetectionResult>.broadcast();
  final _errorController = StreamController<String>.broadcast();

  Stream<ShizukuState> get onShizukuStateChanged =>
      _shizukuStateController.stream;
  Stream<ModelState> get onModelStateChanged => _modelStateController.stream;
  Stream<AutoMonitorState> get onAutoMonitorChanged =>
      _autoMonitorController.stream;
  Stream<({bool bound, int? serviceUid, String message})>
      get onServiceConnectionChanged => _serviceBoundController.stream;
  Stream<StreamStatusEvent> get onStreamStatus => _streamStatusController.stream;
  Stream<DetectionResult> get onPrediction => _predictionController.stream;
  Stream<String> get onError => _errorController.stream;

  ShizukuChannelService() {
    _channel.setMethodCallHandler(_handleNativeCall);
  }

  Future<void> _handleNativeCall(MethodCall call) async {
    switch (call.method) {
      case 'onShizukuStateChanged':
        final args = call.arguments;
        if (args is Map) {
          _shizukuStateController.add(ShizukuState.fromMap(args));
        }
        break;

      case 'onModelStateChanged':
        final args = call.arguments;
        if (args is Map) {
          _modelStateController.add(ModelState.fromMap(args));
        }
        break;

      case 'onAutoMonitorChanged':
        final args = call.arguments;
        if (args is Map) {
          _autoMonitorController.add(AutoMonitorState.fromMap(args));
        }
        break;

      case 'onServiceConnectionChanged':
        final args = call.arguments;
        if (args is Map) {
          _serviceBoundController.add((
            bound: args['bound'] == true,
            serviceUid: args['serviceUid'] as int?,
            message: args['message']?.toString() ?? '',
          ));
        }
        break;

      case 'onStreamStatus':
        final args = call.arguments;
        if (args is Map) {
          _streamStatusController.add(StreamStatusEvent(
            status: StreamStatus.fromString(args['status']?.toString() ?? ''),
            message: args['message']?.toString() ?? '',
          ));
        }
        break;

      case 'onPrediction':
        final rawJson = call.arguments?.toString();
        if (rawJson != null && rawJson.isNotEmpty) {
          _predictionController.add(DetectionResult.fromJsonString(rawJson));
        }
        break;

      case 'onError':
        final args = call.arguments;
        final message = args is Map
            ? (args['message']?.toString() ?? 'Unknown error')
            : (args?.toString() ?? 'Unknown error');
        _errorController.add(message);
        break;
    }
  }

  Future<ShizukuState> checkShizuku() async {
    final result = await _channel.invokeMapMethod<Object?, Object?>('checkShizuku');
    if (result == null) return const ShizukuState();
    return ShizukuState.fromMap(result);
  }

  Future<ModelState> getModelStatus() async {
    final result = await _channel.invokeMapMethod<Object?, Object?>('getModelStatus');
    if (result == null) return const ModelState();
    return ModelState.fromMap(result);
  }

  Future<ModelState> loadModel() async {
    final result = await _channel.invokeMapMethod<Object?, Object?>('loadModel');
    if (result == null) return const ModelState();
    return ModelState.fromMap(result);
  }

  Future<AutoMonitorState> getAutoMonitorStatus() async {
    final result =
        await _channel.invokeMapMethod<Object?, Object?>('getAutoMonitorStatus');
    if (result == null) return const AutoMonitorState();
    return AutoMonitorState.fromMap(result);
  }

  Future<AutoMonitorState> setAutoMonitor(bool enabled) async {
    final result = await _channel.invokeMapMethod<Object?, Object?>(
      'setAutoMonitor',
      {'enabled': enabled},
    );
    if (result == null) return const AutoMonitorState();
    return AutoMonitorState.fromMap(result);
  }

  Future<double> setThreshold(double threshold) async {
    final result = await _channel.invokeMethod<double>(
      'setThreshold',
      {'threshold': threshold},
    );
    return result ?? threshold;
  }

  Future<bool> requestShizukuPermission() async {
    final result = await _channel.invokeMethod<bool>('requestShizukuPermission');
    return result == true;
  }

  Future<void> bindService() async {
    await _channel.invokeMethod<bool>('bindService');
  }

  Future<void> unbindService() async {
    await _channel.invokeMethod<bool>('unbindService');
  }

  Future<void> startStreaming() async {
    await _channel.invokeMethod<bool>('startStreaming');
  }

  Future<void> stopStreaming() async {
    await _channel.invokeMethod<bool>('stopStreaming');
  }

  Future<Map<Object?, Object?>?> getStatus() {
    return _channel.invokeMapMethod<Object?, Object?>('getStatus');
  }

  void dispose() {
    _channel.setMethodCallHandler(null);
    _shizukuStateController.close();
    _modelStateController.close();
    _autoMonitorController.close();
    _serviceBoundController.close();
    _streamStatusController.close();
    _predictionController.close();
    _errorController.close();
  }
}

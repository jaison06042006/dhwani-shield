import 'dart:convert';

class ShizukuState {
  final bool installed;
  final bool binderAlive;
  final bool hasPermission;
  final bool isPreV11;
  final int? version;
  final int? shizukuUid;
  final bool serviceBound;
  final int? serviceUid;

  const ShizukuState({
    this.installed = false,
    this.binderAlive = false,
    this.hasPermission = false,
    this.isPreV11 = false,
    this.version,
    this.shizukuUid,
    this.serviceBound = false,
    this.serviceUid,
  });

  factory ShizukuState.fromMap(Map<Object?, Object?> map) {
    return ShizukuState(
      installed: map['installed'] == true,
      binderAlive: map['binderAlive'] == true,
      hasPermission: map['hasPermission'] == true,
      isPreV11: map['isPreV11'] == true,
      version: map['version'] as int?,
      shizukuUid: map['shizukuUid'] as int?,
      serviceBound: map['serviceBound'] == true,
      serviceUid: map['serviceUid'] as int?,
    );
  }

  ShizukuState copyWith({
    bool? serviceBound,
    int? serviceUid,
  }) {
    return ShizukuState(
      installed: installed,
      binderAlive: binderAlive,
      hasPermission: hasPermission,
      isPreV11: isPreV11,
      version: version,
      shizukuUid: shizukuUid,
      serviceBound: serviceBound ?? this.serviceBound,
      serviceUid: serviceUid ?? this.serviceUid,
    );
  }

  bool get isReady => binderAlive && !isPreV11 && hasPermission;

  String get uidLabel {
    final uid = serviceUid ?? shizukuUid;
    if (uid == null) return 'Unknown';
    if (uid == 0) return 'UID 0 (root)';
    if (uid == 2000) return 'UID 2000 (shell)';
    return 'UID $uid';
  }
}

class ModelState {
  final bool loaded;
  final bool loading;
  final bool exists;
  final String path;
  final double sizeMb;
  final bool ensemble;
  final String? error;
  final double threshold;

  const ModelState({
    this.loaded = false,
    this.loading = false,
    this.exists = false,
    this.path = '',
    this.sizeMb = 0.0,
    this.ensemble = false,
    this.error,
    this.threshold = 0.60,
  });

  factory ModelState.fromMap(Map<Object?, Object?> map) {
    final rawSize = map['sizeMb'];
    final rawThreshold = map['threshold'];
    return ModelState(
      loaded: map['loaded'] == true,
      loading: map['loading'] == true,
      exists: map['exists'] == true,
      path: map['path']?.toString() ?? '',
      sizeMb: rawSize is num ? rawSize.toDouble() : 0.0,
      ensemble: map['ensemble'] == true,
      error: map['error']?.toString(),
      threshold: rawThreshold is num ? rawThreshold.toDouble() : 0.60,
    );
  }

  ModelState copyWith({double? threshold}) {
    return ModelState(
      loaded: loaded,
      loading: loading,
      exists: exists,
      path: path,
      sizeMb: sizeMb,
      ensemble: ensemble,
      error: error,
      threshold: threshold ?? this.threshold,
    );
  }
}

class AutoMonitorState {
  final bool enabled;
  final String callState;
  final bool phonePermission;
  final bool notificationPermission;

  const AutoMonitorState({
    this.enabled = false,
    this.callState = 'IDLE',
    this.phonePermission = false,
    this.notificationPermission = false,
  });

  factory AutoMonitorState.fromMap(Map<Object?, Object?> map) {
    return AutoMonitorState(
      enabled: map['enabled'] == true,
      callState: map['callState']?.toString() ?? 'IDLE',
      phonePermission: map['phonePermission'] == true,
      notificationPermission: map['notificationPermission'] == true,
    );
  }
}

class DetectionResult {
  final String label;
  final double score;
  final double? raw;
  final double? dhwani;
  final double? melody;
  final double? rms;
  final double? speechRatio;
  final int? streak;
  final int? latencyMs;
  final String rawJson;
  final DateTime timestamp;

  const DetectionResult({
    required this.label,
    required this.score,
    this.raw,
    this.dhwani,
    this.melody,
    this.rms,
    this.speechRatio,
    this.streak,
    this.latencyMs,
    required this.rawJson,
    required this.timestamp,
  });

  factory DetectionResult.fromJsonString(String rawJson) {
    try {
      final decoded = jsonDecode(rawJson);
      if (decoded is Map<String, dynamic>) {
        final rawLabel = decoded['label']?.toString().toUpperCase() ?? 'UNKNOWN';
        final rawScore = decoded['score'];
        final rawVal = decoded['raw'];
        final dhwaniVal = decoded['dhwani'];
        final melodyVal = decoded['melody'];
        final rmsVal = decoded['rms'];
        final speechVal = decoded['speechRatio'];
        final streakVal = decoded['streak'];
        final latencyVal = decoded['latencyMs'];
        return DetectionResult(
          label: rawLabel,
          score: rawScore is num ? rawScore.toDouble().clamp(0.0, 1.0) : 0.0,
          raw: rawVal is num ? rawVal.toDouble().clamp(0.0, 1.0) : null,
          dhwani: dhwaniVal is num ? dhwaniVal.toDouble().clamp(0.0, 1.0) : null,
          melody: melodyVal is num ? melodyVal.toDouble().clamp(0.0, 1.0) : null,
          rms: rmsVal is num ? rmsVal.toDouble() : null,
          speechRatio:
              speechVal is num ? speechVal.toDouble().clamp(0.0, 1.0) : null,
          streak: streakVal is num ? streakVal.toInt() : null,
          latencyMs: latencyVal is num ? latencyVal.toInt() : null,
          rawJson: rawJson,
          timestamp: DateTime.now(),
        );
      }
    } catch (_) {
      // Fallback handled below
    }
    return DetectionResult(
      label: 'UNKNOWN',
      score: 0.0,
      rawJson: rawJson,
      timestamp: DateTime.now(),
    );
  }

  String get formattedTime {
    final h = timestamp.hour.toString().padLeft(2, '0');
    final m = timestamp.minute.toString().padLeft(2, '0');
    final s = timestamp.second.toString().padLeft(2, '0');
    return '$h:$m:$s';
  }
}

enum StreamStatus {
  idle,
  connecting,
  streaming,
  stopped,
  error;

  static StreamStatus fromString(String value) {
    switch (value.toUpperCase()) {
      case 'CONNECTING':
        return StreamStatus.connecting;
      case 'STREAMING':
        return StreamStatus.streaming;
      case 'STOPPED':
        return StreamStatus.stopped;
      case 'ERROR':
        return StreamStatus.error;
      default:
        return StreamStatus.idle;
    }
  }

  bool get isActive =>
      this == StreamStatus.connecting || this == StreamStatus.streaming;
}

class StreamStatusEvent {
  final StreamStatus status;
  final String message;

  const StreamStatusEvent({
    required this.status,
    required this.message,
  });
}

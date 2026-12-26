import 'dart:async';
import 'dart:math' as math;

import 'package:flutter/services.dart';
import 'package:material_ui/material_ui.dart';

import 'models/detection_result.dart';
import 'services/shizuku_channel.dart';

void main() {
  WidgetsFlutterBinding.ensureInitialized();
  SystemChrome.setSystemUIOverlayStyle(
    const SystemUiOverlayStyle(
      statusBarColor: Colors.transparent,
      statusBarIconBrightness: Brightness.light,
      systemNavigationBarColor: Color(0xFF060A14),
      systemNavigationBarIconBrightness: Brightness.light,
    ),
  );
  runApp(const DeepfakeDetectorApp());
}

class _Palette {
  static const bgTop = Color(0xFF060A14);
  static const bgMid = Color(0xFF0B1221);
  static const card = Color(0xD90F172A);
  static const cardBorder = Color(0xFF1E293B);
  static const textPrimary = Color(0xFFF8FAFC);
  static const textSecondary = Color(0xFF94A3B8);
  static const textMuted = Color(0xFF64748B);
  static const cyan = Color(0xFF38BDF8);
  static const blue = Color(0xFF3B82F6);
  static const emerald = Color(0xFF10B981);
  static const crimson = Color(0xFFF43F5E);
  static const amber = Color(0xFFF59E0B);
}

class DeepfakeDetectorApp extends StatelessWidget {
  const DeepfakeDetectorApp({super.key});

  @override
  Widget build(BuildContext context) {
    final colorScheme = ColorScheme.fromSeed(
      seedColor: _Palette.cyan,
      brightness: Brightness.dark,
    ).copyWith(
      surface: _Palette.card,
      surfaceContainerHighest: const Color(0xFF1E293B),
      primary: _Palette.cyan,
      secondary: _Palette.emerald,
      error: _Palette.crimson,
    );

    return MaterialApp(
      title: 'Dhwani Shield',
      debugShowCheckedModeBanner: false,
      theme: ThemeData(
        useMaterial3: true,
        brightness: Brightness.dark,
        colorScheme: colorScheme,
        scaffoldBackgroundColor: _Palette.bgTop,
        sliderTheme: SliderThemeData(
          activeTrackColor: _Palette.cyan,
          inactiveTrackColor: const Color(0xFF1E293B),
          thumbColor: Colors.white,
          overlayColor: _Palette.cyan.withValues(alpha: 0.18),
          trackHeight: 5,
          thumbShape: const RoundSliderThumbShape(enabledThumbRadius: 8),
        ),
        switchTheme: SwitchThemeData(
          thumbColor: WidgetStateProperty.resolveWith((states) {
            if (states.contains(WidgetState.selected)) return Colors.white;
            return const Color(0xFF94A3B8);
          }),
          trackColor: WidgetStateProperty.resolveWith((states) {
            if (states.contains(WidgetState.selected)) return _Palette.emerald;
            return const Color(0xFF1E293B);
          }),
          trackOutlineColor: WidgetStateProperty.resolveWith((states) {
            if (states.contains(WidgetState.selected)) {
              return _Palette.emerald.withValues(alpha: 0.4);
            }
            return const Color(0xFF334155);
          }),
        ),
      ),
      home: const DetectorHomePage(),
    );
  }
}

class DetectorHomePage extends StatefulWidget {
  const DetectorHomePage({super.key});

  @override
  State<DetectorHomePage> createState() => _DetectorHomePageState();
}

class _DetectorHomePageState extends State<DetectorHomePage>
    with WidgetsBindingObserver, SingleTickerProviderStateMixin {
  final ShizukuChannelService _shizuku = ShizukuChannelService();

  final List<StreamSubscription<dynamic>> _subscriptions = [];
  final List<DetectionResult> _history = [];

  late final AnimationController _pulseController;

  ShizukuState _shizukuState = const ShizukuState();
  ModelState _modelState = const ModelState();
  AutoMonitorState _autoMonitor = const AutoMonitorState();
  StreamStatus _streamStatus = StreamStatus.idle;
  String _statusMessage = 'On-device AI • Zero internet needed';
  DetectionResult? _latestResult;
  String? _errorMessage;
  bool _checkingShizuku = false;
  double _threshold = 0.60;

  @override
  void initState() {
    super.initState();
    WidgetsBinding.instance.addObserver(this);
    _pulseController = AnimationController(
      vsync: this,
      duration: const Duration(milliseconds: 2200),
    )..repeat();
    _wireListeners();
    _refreshAll();
  }

  @override
  void dispose() {
    WidgetsBinding.instance.removeObserver(this);
    _pulseController.dispose();
    for (final sub in _subscriptions) {
      sub.cancel();
    }
    _shizuku.dispose();
    super.dispose();
  }

  @override
  void didChangeAppLifecycleState(AppLifecycleState state) {
    if (state == AppLifecycleState.resumed) {
      _refreshAll();
    }
  }

  void _wireListeners() {
    _subscriptions.add(
      _shizuku.onShizukuStateChanged.listen((state) {
        if (!mounted) return;
        setState(() => _shizukuState = state);
      }),
    );

    _subscriptions.add(
      _shizuku.onModelStateChanged.listen((state) {
        if (!mounted) return;
        setState(() {
          _modelState = state;
          _threshold = state.threshold;
        });
      }),
    );

    _subscriptions.add(
      _shizuku.onAutoMonitorChanged.listen((state) {
        if (!mounted) return;
        setState(() => _autoMonitor = state);
      }),
    );

    _subscriptions.add(
      _shizuku.onServiceConnectionChanged.listen((event) {
        if (!mounted) return;
        setState(() {
          _shizukuState = _shizukuState.copyWith(
            serviceBound: event.bound,
            serviceUid: event.serviceUid,
          );
        });
      }),
    );

    _subscriptions.add(
      _shizuku.onStreamStatus.listen((event) {
        if (!mounted) return;
        setState(() {
          _streamStatus = event.status;
          _statusMessage = event.message;
          if (event.status == StreamStatus.streaming ||
              event.status == StreamStatus.connecting) {
            _errorMessage = null;
          }
        });
      }),
    );

    _subscriptions.add(
      _shizuku.onPrediction.listen((result) {
        if (!mounted) return;
        setState(() {
          _latestResult = result;
          _history.insert(0, result);
          if (_history.length > 30) {
            _history.removeLast();
          }
        });
      }),
    );

    _subscriptions.add(
      _shizuku.onError.listen((message) {
        if (!mounted) return;
        setState(() => _errorMessage = message);
      }),
    );
  }

  Future<void> _refreshAll() async {
    await Future.wait([
      _refreshShizukuState(),
      _refreshModelState(),
      _refreshAutoMonitorState(),
    ]);
  }

  Future<void> _refreshAutoMonitorState() async {
    try {
      final state = await _shizuku.getAutoMonitorStatus();
      if (!mounted) return;
      setState(() => _autoMonitor = state);
    } on PlatformException catch (_) {}
  }

  Future<void> _toggleAutoMonitor(bool enabled) async {
    HapticFeedback.selectionClick();
    setState(() => _errorMessage = null);
    try {
      final state = await _shizuku.setAutoMonitor(enabled);
      if (!mounted) return;
      setState(() => _autoMonitor = state);
    } on PlatformException catch (e) {
      if (!mounted) return;
      setState(() {
        _errorMessage = e.message ?? 'Failed to toggle live call monitoring';
      });
    }
  }

  Future<void> _refreshShizukuState() async {
    if (_checkingShizuku) return;
    setState(() => _checkingShizuku = true);
    try {
      final state = await _shizuku.checkShizuku();
      if (!mounted) return;
      setState(() => _shizukuState = state);
    } on PlatformException catch (e) {
      if (!mounted) return;
      setState(() {
        _errorMessage = e.message ?? 'Failed to check Shizuku status';
      });
    } finally {
      if (mounted) {
        setState(() => _checkingShizuku = false);
      }
    }
  }

  Future<void> _refreshModelState() async {
    try {
      final state = await _shizuku.getModelStatus();
      if (!mounted) return;
      setState(() {
        _modelState = state;
        _threshold = state.threshold;
      });
      if (!state.loaded && !state.loading && state.exists) {
        await _shizuku.loadModel();
      }
    } on PlatformException catch (e) {
      if (!mounted) return;
      setState(() {
        _errorMessage = e.message ?? 'Failed to check ONNX model status';
      });
    }
  }

  Future<void> _reloadModel() async {
    HapticFeedback.lightImpact();
    setState(() => _errorMessage = null);
    try {
      final state = await _shizuku.loadModel();
      if (!mounted) return;
      setState(() => _modelState = state);
    } on PlatformException catch (e) {
      if (!mounted) return;
      setState(() {
        _errorMessage = e.message ?? 'Failed to load ONNX model';
      });
    }
  }

  Future<void> _updateThreshold(double value) async {
    setState(() => _threshold = value);
    try {
      await _shizuku.setThreshold(value);
      if (!mounted) return;
      setState(() {
        _modelState = _modelState.copyWith(threshold: value);
      });
    } on PlatformException catch (_) {}
  }

  Future<void> _requestPermission() async {
    HapticFeedback.selectionClick();
    setState(() => _errorMessage = null);
    try {
      final granted = await _shizuku.requestShizukuPermission();
      if (granted && mounted) {
        await _refreshShizukuState();
      }
    } on PlatformException catch (e) {
      if (!mounted) return;
      setState(() {
        _errorMessage = e.message ?? 'Failed to request Shizuku permission';
      });
    }
  }

  Future<void> _toggleDetection() async {
    HapticFeedback.mediumImpact();
    setState(() => _errorMessage = null);

    if (_streamStatus.isActive) {
      try {
        await _shizuku.stopStreaming();
      } on PlatformException catch (e) {
        if (!mounted) return;
        setState(() {
          _errorMessage = e.message ?? 'Failed to stop detection';
        });
      }
      return;
    }

    if (!_modelState.loaded) {
      setState(() {
        _errorMessage = _modelState.loading
            ? 'Dhwani INT8 model is still loading—wait a moment.'
            : 'ONNX model not found. Place dhwani_int8.onnx in app storage.';
      });
      return;
    }

    if (!_shizukuState.isReady) {
      setState(() {
        _errorMessage = !_shizukuState.binderAlive
            ? 'Shizuku is not running. Start Shizuku and tap Refresh.'
            : 'Grant Shizuku permission before starting live detection.';
      });
      return;
    }

    try {
      await _shizuku.startStreaming();
    } on PlatformException catch (e) {
      if (!mounted) return;
      setState(() {
        _errorMessage = e.message ?? 'Failed to start detection';
        _streamStatus = StreamStatus.error;
      });
    }
  }

  Color _accentForState() {
    return switch (_latestResult?.label) {
      'DEEPFAKE' => _Palette.crimson,
      'REAL' => _Palette.emerald,
      'SILENCE' => _Palette.amber,
      _ => _streamStatus == StreamStatus.streaming
          ? _Palette.emerald
          : _Palette.cyan,
    };
  }

  @override
  Widget build(BuildContext context) {
    final accent = _accentForState();
    final isActive = _streamStatus.isActive;

    return Scaffold(
      body: Stack(
        children: [
          // Deep obsidian backdrop with verdict-tinted ambient glow
          const Positioned.fill(
            child: DecoratedBox(
              decoration: BoxDecoration(
                gradient: LinearGradient(
                  begin: Alignment.topCenter,
                  end: Alignment.bottomCenter,
                  colors: [
                    _Palette.bgMid,
                    _Palette.bgTop,
                    _Palette.bgTop,
                  ],
                ),
              ),
            ),
          ),
          Positioned(
            top: -120,
            left: -80,
            right: -80,
            height: 420,
            child: AnimatedContainer(
              duration: const Duration(milliseconds: 500),
              decoration: BoxDecoration(
                gradient: RadialGradient(
                  center: const Alignment(0, -0.15),
                  radius: 0.9,
                  colors: [
                    accent.withValues(alpha: isActive ? 0.22 : 0.13),
                    Colors.transparent,
                  ],
                ),
              ),
            ),
          ),

          // Main scrollable layout
          SafeArea(
            child: CustomScrollView(
              physics: const BouncingScrollPhysics(),
              slivers: [
                SliverPadding(
                  padding: const EdgeInsets.fromLTRB(18, 12, 18, 6),
                  sliver: SliverToBoxAdapter(
                    child: _TopHeader(
                      status: _streamStatus,
                      autoEnabled: _autoMonitor.enabled,
                    ),
                  ),
                ),
                SliverPadding(
                  padding: const EdgeInsets.fromLTRB(18, 12, 18, 0),
                  sliver: SliverToBoxAdapter(
                    child: _VerdictHero(
                      result: _latestResult,
                      status: _streamStatus,
                      statusMessage: _statusMessage,
                      accent: accent,
                      pulse: _pulseController,
                    ),
                  ),
                ),
                if (_errorMessage != null)
                  SliverPadding(
                    padding: const EdgeInsets.fromLTRB(18, 14, 18, 0),
                    sliver: SliverToBoxAdapter(
                      child: _ErrorBanner(
                        message: _errorMessage!,
                        onDismiss: () => setState(() => _errorMessage = null),
                      ),
                    ),
                  ),
                SliverPadding(
                  padding: const EdgeInsets.fromLTRB(18, 16, 18, 0),
                  sliver: SliverToBoxAdapter(
                    child: _PrimaryActionButton(
                      isActive: isActive,
                      isConnecting: _streamStatus == StreamStatus.connecting,
                      onTap: _toggleDetection,
                    ),
                  ),
                ),
                SliverPadding(
                  padding: const EdgeInsets.fromLTRB(18, 18, 18, 0),
                  sliver: SliverToBoxAdapter(
                    child: _AutoCallCard(
                      state: _autoMonitor,
                      onChanged: _toggleAutoMonitor,
                    ),
                  ),
                ),
                SliverPadding(
                  padding: const EdgeInsets.fromLTRB(18, 14, 18, 0),
                  sliver: SliverToBoxAdapter(
                    child: _SensitivityCard(
                      threshold: _threshold,
                      onChanged: _updateThreshold,
                    ),
                  ),
                ),
                SliverPadding(
                  padding: const EdgeInsets.fromLTRB(18, 14, 18, 0),
                  sliver: SliverToBoxAdapter(
                    child: _SystemReadinessCard(
                      modelState: _modelState,
                      shizukuState: _shizukuState,
                      checkingShizuku: _checkingShizuku,
                      onRefreshShizuku: _refreshShizukuState,
                      onRequestPermission: _requestPermission,
                      onReloadModel: _reloadModel,
                    ),
                  ),
                ),
                SliverPadding(
                  padding: const EdgeInsets.fromLTRB(18, 14, 18, 32),
                  sliver: SliverToBoxAdapter(
                    child: _HistoryCard(
                      history: _history,
                      onClear: () => setState(() {
                        _history.clear();
                        _latestResult = null;
                      }),
                    ),
                  ),
                ),
              ],
            ),
          ),
        ],
      ),
    );
  }
}

class _GlassCard extends StatelessWidget {
  final Widget child;
  final EdgeInsetsGeometry padding;
  final Color? borderColor;

  const _GlassCard({
    required this.child,
    this.padding = const EdgeInsets.all(16),
    this.borderColor,
  });

  @override
  Widget build(BuildContext context) {
    return Container(
      padding: padding,
      decoration: BoxDecoration(
        color: _Palette.card,
        borderRadius: BorderRadius.circular(22),
        border: Border.all(color: borderColor ?? _Palette.cardBorder),
        boxShadow: [
          BoxShadow(
            color: Colors.black.withValues(alpha: 0.28),
            blurRadius: 18,
            offset: const Offset(0, 8),
          ),
        ],
      ),
      child: child,
    );
  }
}

class _TopHeader extends StatelessWidget {
  final StreamStatus status;
  final bool autoEnabled;

  const _TopHeader({required this.status, required this.autoEnabled});

  @override
  Widget build(BuildContext context) {
    final (label, color) = switch (status) {
      StreamStatus.streaming => ('LIVE', _Palette.emerald),
      StreamStatus.connecting => ('STARTING', _Palette.amber),
      StreamStatus.error => ('ERROR', _Palette.crimson),
      StreamStatus.stopped => ('READY', _Palette.cyan),
      StreamStatus.idle => (autoEnabled ? 'ARMED' : 'OFFLINE', _Palette.cyan),
    };

    return Row(
      children: [
        Container(
          width: 40,
          height: 40,
          decoration: BoxDecoration(
            borderRadius: BorderRadius.circular(13),
            gradient: const LinearGradient(
              begin: Alignment.topLeft,
              end: Alignment.bottomRight,
              colors: [_Palette.cyan, _Palette.blue],
            ),
            boxShadow: [
              BoxShadow(
                color: _Palette.cyan.withValues(alpha: 0.35),
                blurRadius: 14,
                offset: const Offset(0, 4),
              ),
            ],
          ),
          child: const Icon(
            Icons.shield_rounded,
            color: Colors.white,
            size: 22,
          ),
        ),
        const SizedBox(width: 12),
        const Expanded(
          child: Column(
            crossAxisAlignment: CrossAxisAlignment.start,
            children: [
              Text(
                'Dhwani Shield',
                style: TextStyle(
                  fontSize: 19,
                  fontWeight: FontWeight.w700,
                  letterSpacing: -0.3,
                  color: _Palette.textPrimary,
                ),
              ),
              Text(
                'On-Device Call Deepfake Guard',
                style: TextStyle(
                  fontSize: 11.5,
                  color: _Palette.textSecondary,
                ),
              ),
            ],
          ),
        ),
        Container(
          padding: const EdgeInsets.symmetric(horizontal: 11, vertical: 6),
          decoration: BoxDecoration(
            color: color.withValues(alpha: 0.14),
            borderRadius: BorderRadius.circular(999),
            border: Border.all(color: color.withValues(alpha: 0.45)),
          ),
          child: Row(
            mainAxisSize: MainAxisSize.min,
            children: [
              Container(
                width: 7,
                height: 7,
                decoration: BoxDecoration(
                  color: color,
                  shape: BoxShape.circle,
                  boxShadow: [
                    BoxShadow(
                      color: color.withValues(alpha: 0.8),
                      blurRadius: 6,
                    ),
                  ],
                ),
              ),
              const SizedBox(width: 6),
              Text(
                label,
                style: TextStyle(
                  color: color,
                  fontSize: 10.5,
                  fontWeight: FontWeight.w800,
                  letterSpacing: 0.8,
                ),
              ),
            ],
          ),
        ),
      ],
    );
  }
}

class _VerdictHero extends StatelessWidget {
  final DetectionResult? result;
  final StreamStatus status;
  final String statusMessage;
  final Color accent;
  final Animation<double> pulse;

  const _VerdictHero({
    required this.result,
    required this.status,
    required this.statusMessage,
    required this.accent,
    required this.pulse,
  });

  @override
  Widget build(BuildContext context) {
    final label = result?.label ??
        (status == StreamStatus.streaming ? 'LISTENING' : 'PROTECTED');
    final score = result?.score ?? 0.0;
    final isActive = status.isActive;

    final (icon, subtitle) = switch (result?.label) {
      'DEEPFAKE' => (
          Icons.gpp_bad_rounded,
          'Synthetic voice artifacts detected',
        ),
      'REAL' => (
          Icons.verified_user_rounded,
          'Natural human voice characteristics',
        ),
      'SILENCE' => (
          Icons.graphic_eq_rounded,
          'Waiting for active caller speech',
        ),
      _ => (
          isActive ? Icons.radar_rounded : Icons.security_rounded,
          statusMessage,
        ),
    };

    return _GlassCard(
      padding: const EdgeInsets.fromLTRB(20, 26, 20, 20),
      borderColor: accent.withValues(alpha: 0.35),
      child: Column(
        children: [
          SizedBox(
            width: 174,
            height: 174,
            child: AnimatedBuilder(
              animation: pulse,
              builder: (context, child) {
                final wave = isActive
                    ? (0.5 + 0.5 * math.sin(pulse.value * 2 * math.pi))
                    : 0.0;
                return Stack(
                  alignment: Alignment.center,
                  children: [
                    // Subtle breathing outer halo
                    Container(
                      width: 152 + wave * 18,
                      height: 152 + wave * 18,
                      decoration: BoxDecoration(
                        shape: BoxShape.circle,
                        color: accent.withValues(alpha: 0.05 + wave * 0.06),
                      ),
                    ),
                    // Probability arc gauge
                    TweenAnimationBuilder<double>(
                      tween: Tween(begin: 0.0, end: score),
                      duration: const Duration(milliseconds: 450),
                      curve: Curves.easeOutCubic,
                      builder: (context, animScore, _) {
                        return CustomPaint(
                          size: const Size(156, 156),
                          painter: _ArcGaugePainter(
                            progress: result == null ? 0.0 : animScore,
                            color: accent,
                            trackColor: const Color(0xFF1E293B),
                          ),
                        );
                      },
                    ),
                    // Inner medallion
                    Container(
                      width: 118,
                      height: 118,
                      decoration: BoxDecoration(
                        shape: BoxShape.circle,
                        gradient: RadialGradient(
                          colors: [
                            accent.withValues(alpha: 0.22),
                            const Color(0xFF0B1221),
                          ],
                        ),
                        border: Border.all(
                          color: accent.withValues(alpha: 0.38),
                        ),
                      ),
                      child: Column(
                        mainAxisAlignment: MainAxisAlignment.center,
                        children: [
                          Icon(icon, color: accent, size: 38),
                          const SizedBox(height: 6),
                          Text(
                            result == null
                                ? (isActive ? 'SCAN' : 'READY')
                                : '${(score * 100).toStringAsFixed(0)}%',
                            style: TextStyle(
                              fontSize: 20,
                              fontWeight: FontWeight.w800,
                              color: result == null
                                  ? _Palette.textSecondary
                                  : _Palette.textPrimary,
                              letterSpacing: 0.5,
                            ),
                          ),
                        ],
                      ),
                    ),
                  ],
                );
              },
            ),
          ),
          const SizedBox(height: 16),
          AnimatedSwitcher(
            duration: const Duration(milliseconds: 250),
            child: Text(
              label,
              key: ValueKey(label),
              style: TextStyle(
                fontSize: 28,
                fontWeight: FontWeight.w800,
                letterSpacing: 1.4,
                color: accent,
              ),
            ),
          ),
          const SizedBox(height: 4),
          Text(
            subtitle,
            textAlign: TextAlign.center,
            style: const TextStyle(
              fontSize: 13,
              color: _Palette.textSecondary,
            ),
          ),
          const SizedBox(height: 16),
          _LiveWaveform(
            active: isActive,
            rms: result?.rms ?? 0.0,
            color: accent,
            animation: pulse,
          ),
          if (result != null) ...[
            const SizedBox(height: 16),
            Wrap(
              alignment: WrapAlignment.center,
              spacing: 8,
              runSpacing: 8,
              children: [
                if (result!.dhwani != null)
                  _MetricChip(
                    label: 'DHW',
                    value: '${(result!.dhwani! * 100).toStringAsFixed(0)}%',
                    valueColor: result!.dhwani! >= 0.60 ? _Palette.crimson : null,
                  ),
                if (result!.melody != null)
                  _MetricChip(
                    label: 'MM',
                    value: '${(result!.melody! * 100).toStringAsFixed(0)}%',
                    valueColor: result!.melody! >= 0.60 ? _Palette.crimson : null,
                  ),
                if (result!.rms != null)
                  _MetricChip(
                    label: 'RMS',
                    value: result!.rms!.toStringAsFixed(3),
                  ),
                if (result!.speechRatio != null)
                  _MetricChip(
                    label: 'VOICE',
                    value: '${(result!.speechRatio! * 100).toStringAsFixed(0)}%',
                  ),
                if (result!.latencyMs != null && result!.latencyMs! > 0)
                  _MetricChip(
                    label: 'TIME',
                    value: '${result!.latencyMs}ms',
                    valueColor: _Palette.cyan,
                  ),
              ],
            ),
          ],
        ],
      ),
    );
  }
}

class _ArcGaugePainter extends CustomPainter {
  final double progress;
  final Color color;
  final Color trackColor;

  _ArcGaugePainter({
    required this.progress,
    required this.color,
    required this.trackColor,
  });

  @override
  void paint(Canvas canvas, Size size) {
    final center = Offset(size.width / 2, size.height / 2);
    final radius = (size.width / 2) - 6;
    const strokeWidth = 8.0;
    const startAngle = -math.pi * 0.5;

    final trackPaint = Paint()
      ..color = trackColor
      ..style = PaintingStyle.stroke
      ..strokeWidth = strokeWidth
      ..strokeCap = StrokeCap.round;

    canvas.drawCircle(center, radius, trackPaint);

    if (progress > 0.005) {
      final sweepAngle = 2 * math.pi * progress.clamp(0.0, 1.0);
      final progressPaint = Paint()
        ..color = color
        ..style = PaintingStyle.stroke
        ..strokeWidth = strokeWidth
        ..strokeCap = StrokeCap.round;

      final glowPaint = Paint()
        ..color = color.withValues(alpha: 0.35)
        ..style = PaintingStyle.stroke
        ..strokeWidth = strokeWidth + 5
        ..strokeCap = StrokeCap.round
        ..maskFilter = const MaskFilter.blur(BlurStyle.normal, 5);

      final rect = Rect.fromCircle(center: center, radius: radius);
      canvas.drawArc(rect, startAngle, sweepAngle, false, glowPaint);
      canvas.drawArc(rect, startAngle, sweepAngle, false, progressPaint);
    }
  }

  @override
  bool shouldRepaint(_ArcGaugePainter old) =>
      old.progress != progress || old.color != color;
}

class _LiveWaveform extends StatelessWidget {
  final bool active;
  final double rms;
  final Color color;
  final Animation<double> animation;

  const _LiveWaveform({
    required this.active,
    required this.rms,
    required this.color,
    required this.animation,
  });

  @override
  Widget build(BuildContext context) {
    return SizedBox(
      height: 26,
      child: AnimatedBuilder(
        animation: animation,
        builder: (context, _) {
          const barCount = 19;
          final ampBoost = active ? (0.45 + (rms * 5.0).clamp(0.0, 0.55)) : 0.14;
          return Row(
            mainAxisAlignment: MainAxisAlignment.center,
            children: List.generate(barCount, (i) {
              final centerDist = (i - (barCount - 1) / 2).abs() / (barCount / 2);
              final envelope = (1.0 - centerDist * 0.72).clamp(0.2, 1.0);
              final phase = animation.value * 2 * math.pi + i * 0.55;
              final osc = active ? (0.35 + 0.65 * (0.5 + 0.5 * math.sin(phase))) : 0.35;
              final h = (4.0 + 22.0 * envelope * ampBoost * osc).clamp(4.0, 26.0);
              return Container(
                width: 3.5,
                height: h,
                margin: const EdgeInsets.symmetric(horizontal: 2.2),
                decoration: BoxDecoration(
                  color: color.withValues(alpha: active ? 0.75 : 0.25),
                  borderRadius: BorderRadius.circular(999),
                ),
              );
            }),
          );
        },
      ),
    );
  }
}

class _MetricChip extends StatelessWidget {
  final String label;
  final String value;
  final Color? valueColor;

  const _MetricChip({
    required this.label,
    required this.value,
    this.valueColor,
  });

  @override
  Widget build(BuildContext context) {
    return Container(
      padding: const EdgeInsets.symmetric(horizontal: 10, vertical: 6),
      decoration: BoxDecoration(
        color: const Color(0xFF060A14).withValues(alpha: 0.72),
        borderRadius: BorderRadius.circular(10),
        border: Border.all(color: const Color(0xFF1E293B)),
      ),
      child: Row(
        mainAxisSize: MainAxisSize.min,
        children: [
          Text(
            '$label ',
            style: const TextStyle(
              fontSize: 9.5,
              fontWeight: FontWeight.w700,
              letterSpacing: 0.6,
              color: _Palette.textMuted,
            ),
          ),
          Text(
            value,
            style: TextStyle(
              fontFamily: 'monospace',
              fontSize: 11.5,
              fontWeight: FontWeight.w700,
              color: valueColor ?? _Palette.textPrimary,
            ),
          ),
        ],
      ),
    );
  }
}

class _PrimaryActionButton extends StatelessWidget {
  final bool isActive;
  final bool isConnecting;
  final VoidCallback onTap;

  const _PrimaryActionButton({
    required this.isActive,
    required this.isConnecting,
    required this.onTap,
  });

  @override
  Widget build(BuildContext context) {
    final gradientColors = isActive
        ? const [Color(0xFFFB7185), _Palette.crimson]
        : const [_Palette.cyan, _Palette.blue];
    final shadowColor = isActive ? _Palette.crimson : _Palette.blue;

    return Material(
      color: Colors.transparent,
      child: InkWell(
        onTap: onTap,
        borderRadius: BorderRadius.circular(18),
        child: Ink(
          height: 58,
          decoration: BoxDecoration(
            borderRadius: BorderRadius.circular(18),
            gradient: LinearGradient(
              begin: Alignment.topLeft,
              end: Alignment.bottomRight,
              colors: gradientColors,
            ),
            boxShadow: [
              BoxShadow(
                color: shadowColor.withValues(alpha: 0.35),
                blurRadius: 18,
                offset: const Offset(0, 7),
              ),
            ],
          ),
          child: Row(
            mainAxisAlignment: MainAxisAlignment.center,
            children: [
              if (isConnecting)
                const SizedBox(
                  width: 20,
                  height: 20,
                  child: CircularProgressIndicator(
                    strokeWidth: 2.2,
                    color: Colors.white,
                  ),
                )
              else
                Icon(
                  isActive
                      ? Icons.stop_rounded
                      : Icons.play_arrow_rounded,
                  color: Colors.white,
                  size: 26,
                ),
              const SizedBox(width: 8),
              Text(
                isActive ? 'Stop Detection' : 'Start Live Protection',
                style: const TextStyle(
                  fontSize: 16,
                  fontWeight: FontWeight.w700,
                  color: Colors.white,
                  letterSpacing: 0.2,
                ),
              ),
            ],
          ),
        ),
      ),
    );
  }
}

class _AutoCallCard extends StatelessWidget {
  final AutoMonitorState state;
  final ValueChanged<bool> onChanged;

  const _AutoCallCard({
    required this.state,
    required this.onChanged,
  });

  @override
  Widget build(BuildContext context) {
    final callLabel = switch (state.callState) {
      'OFFHOOK' => 'Call Active',
      'RINGING' => 'Ringing',
      _ => 'Standby',
    };

    return _GlassCard(
      borderColor: state.enabled
          ? _Palette.emerald.withValues(alpha: 0.4)
          : _Palette.cardBorder,
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.start,
        children: [
          Row(
            children: [
              Container(
                width: 38,
                height: 38,
                decoration: BoxDecoration(
                  color: (state.enabled ? _Palette.emerald : _Palette.cyan)
                      .withValues(alpha: 0.14),
                  borderRadius: BorderRadius.circular(12),
                ),
                child: Icon(
                  Icons.phone_in_talk_rounded,
                  color: state.enabled ? _Palette.emerald : _Palette.cyan,
                  size: 20,
                ),
              ),
              const SizedBox(width: 12),
              const Expanded(
                child: Column(
                  crossAxisAlignment: CrossAxisAlignment.start,
                  children: [
                    Text(
                      'Auto-Detect Live Calls',
                      style: TextStyle(
                        fontSize: 15,
                        fontWeight: FontWeight.w700,
                        color: _Palette.textPrimary,
                      ),
                    ),
                    Text(
                      'Hands-free alerts during calls',
                      style: TextStyle(
                        fontSize: 11.5,
                        color: _Palette.textSecondary,
                      ),
                    ),
                  ],
                ),
              ),
              Switch(
                value: state.enabled,
                onChanged: onChanged,
              ),
            ],
          ),
          const SizedBox(height: 12),
          Wrap(
            spacing: 8,
            runSpacing: 8,
            children: [
              _PillBadge(
                label: callLabel,
                ok: state.callState == 'OFFHOOK',
                activeColor: _Palette.emerald,
              ),
              _PillBadge(
                label: state.phonePermission ? 'Phone' : 'Phone Perm',
                ok: state.phonePermission,
              ),
              _PillBadge(
                label: state.notificationPermission ? 'Alerts' : 'Alerts Off',
                ok: state.notificationPermission,
              ),
            ],
          ),
        ],
      ),
    );
  }
}

class _SensitivityCard extends StatelessWidget {
  final double threshold;
  final ValueChanged<double> onChanged;

  const _SensitivityCard({
    required this.threshold,
    required this.onChanged,
  });

  @override
  Widget build(BuildContext context) {
    final modeLabel = threshold <= 0.50
        ? 'High Sensitivity'
        : threshold >= 0.75
            ? 'Low False Alarms'
            : 'Balanced';

    return _GlassCard(
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.start,
        children: [
          Row(
            children: [
              const Icon(Icons.tune_rounded, color: _Palette.cyan, size: 18),
              const SizedBox(width: 8),
              const Expanded(
                child: Text(
                  'Detection Threshold',
                  style: TextStyle(
                    fontSize: 14,
                    fontWeight: FontWeight.w700,
                    color: _Palette.textPrimary,
                  ),
                ),
              ),
              if ((threshold - 0.60).abs() > 0.01) ...[
                TextButton(
                  onPressed: () => onChanged(0.60),
                  style: TextButton.styleFrom(
                    foregroundColor: _Palette.cyan,
                    visualDensity: VisualDensity.compact,
                    padding: const EdgeInsets.symmetric(horizontal: 8),
                  ),
                  child: const Text('Reset 60%', style: TextStyle(fontSize: 11)),
                ),
              ],
              Container(
                padding: const EdgeInsets.symmetric(horizontal: 9, vertical: 4),
                decoration: BoxDecoration(
                  color: (threshold >= 0.78 ? _Palette.amber : _Palette.cyan)
                      .withValues(alpha: 0.14),
                  borderRadius: BorderRadius.circular(8),
                ),
                child: Text(
                  '${(threshold * 100).toStringAsFixed(0)}%',
                  style: TextStyle(
                    fontFamily: 'monospace',
                    fontSize: 12,
                    fontWeight: FontWeight.w700,
                    color: threshold >= 0.78 ? _Palette.amber : _Palette.cyan,
                  ),
                ),
              ),
            ],
          ),
          const SizedBox(height: 8),
          Slider(
            value: threshold.clamp(0.30, 0.90),
            min: 0.30,
            max: 0.90,
            divisions: 12,
            onChanged: onChanged,
          ),
          Row(
            mainAxisAlignment: MainAxisAlignment.spaceBetween,
            children: [
              const Text(
                'Sensitive',
                style: TextStyle(fontSize: 10.5, color: _Palette.textMuted),
              ),
              Text(
                modeLabel,
                style: const TextStyle(
                  fontSize: 11,
                  fontWeight: FontWeight.w600,
                  color: _Palette.textSecondary,
                ),
              ),
              const Text(
                'Strict',
                style: TextStyle(fontSize: 10.5, color: _Palette.textMuted),
              ),
            ],
          ),
          if (threshold >= 0.78) ...[
            const SizedBox(height: 8),
            const Text(
              'High threshold may miss real AI voices. Recommended: 60%.',
              style: TextStyle(
                fontSize: 11,
                color: _Palette.amber,
                fontWeight: FontWeight.w500,
              ),
            ),
          ],
        ],
      ),
    );
  }
}

class _SystemReadinessCard extends StatelessWidget {
  final ModelState modelState;
  final ShizukuState shizukuState;
  final bool checkingShizuku;
  final VoidCallback onRefreshShizuku;
  final VoidCallback onRequestPermission;
  final VoidCallback onReloadModel;

  const _SystemReadinessCard({
    required this.modelState,
    required this.shizukuState,
    required this.checkingShizuku,
    required this.onRefreshShizuku,
    required this.onRequestPermission,
    required this.onReloadModel,
  });

  @override
  Widget build(BuildContext context) {
    final modelOk = modelState.loaded;
    final shizukuOk = shizukuState.isReady;

    return _GlassCard(
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.start,
        children: [
          Row(
            children: [
              const Icon(
                Icons.verified_outlined,
                color: _Palette.cyan,
                size: 18,
              ),
              const SizedBox(width: 8),
              const Expanded(
                child: Text(
                  'System Readiness',
                  style: TextStyle(
                    fontSize: 14,
                    fontWeight: FontWeight.w700,
                    color: _Palette.textPrimary,
                  ),
                ),
              ),
              if (checkingShizuku || modelState.loading)
                const SizedBox(
                  width: 16,
                  height: 16,
                  child: CircularProgressIndicator(strokeWidth: 2),
                )
              else
                IconButton(
                  tooltip: 'Refresh status',
                  visualDensity: VisualDensity.compact,
                  onPressed: () {
                    onRefreshShizuku();
                    if (!modelOk) onReloadModel();
                  },
                  icon: const Icon(
                    Icons.refresh_rounded,
                    size: 19,
                    color: _Palette.textSecondary,
                  ),
                ),
            ],
          ),
          const SizedBox(height: 10),
          _ReadinessRow(
            icon: Icons.memory_rounded,
            title: modelState.ensemble
                ? 'Dual AI Ensemble (INT8)'
                : 'Dhwani INT8 Model',
            subtitle: modelOk
                ? (modelState.ensemble
                    ? 'Dhwani + MelodyMachine V2 • ${modelState.sizeMb.toStringAsFixed(0)} MB'
                    : '${modelState.sizeMb.toStringAsFixed(0)} MB • Offline ready')
                : modelState.loading
                    ? 'Extracting / loading offline AI models...'
                    : (modelState.error ?? 'Model missing'),
            ok: modelOk,
          ),
          const Divider(height: 20, color: Color(0xFF1E293B)),
          _ReadinessRow(
            icon: Icons.admin_panel_settings_rounded,
            title: 'Shizuku Audio Bridge',
            subtitle: shizukuOk
                ? 'Active • ${shizukuState.uidLabel}'
                : shizukuState.binderAlive
                    ? 'Running • Permission needed'
                    : (shizukuState.installed
                        ? 'Installed • Start Shizuku'
                        : 'Shizuku not installed'),
            ok: shizukuOk,
          ),
          if (shizukuState.binderAlive &&
              !shizukuState.hasPermission &&
              !shizukuState.isPreV11) ...[
            const SizedBox(height: 12),
            SizedBox(
              width: double.infinity,
              child: OutlinedButton.icon(
                onPressed: onRequestPermission,
                icon: const Icon(Icons.key_rounded, size: 17),
                label: const Text('Grant Shizuku Permission'),
                style: OutlinedButton.styleFrom(
                  foregroundColor: _Palette.cyan,
                  side: BorderSide(color: _Palette.cyan.withValues(alpha: 0.45)),
                  shape: RoundedRectangleBorder(
                    borderRadius: BorderRadius.circular(12),
                  ),
                ),
              ),
            ),
          ],
        ],
      ),
    );
  }
}

class _ReadinessRow extends StatelessWidget {
  final IconData icon;
  final String title;
  final String subtitle;
  final bool ok;

  const _ReadinessRow({
    required this.icon,
    required this.title,
    required this.subtitle,
    required this.ok,
  });

  @override
  Widget build(BuildContext context) {
    final color = ok ? _Palette.emerald : _Palette.amber;
    return Row(
      children: [
        Container(
          width: 34,
          height: 34,
          decoration: BoxDecoration(
            color: color.withValues(alpha: 0.13),
            borderRadius: BorderRadius.circular(10),
          ),
          child: Icon(icon, size: 18, color: color),
        ),
        const SizedBox(width: 12),
        Expanded(
          child: Column(
            crossAxisAlignment: CrossAxisAlignment.start,
            children: [
              Text(
                title,
                style: const TextStyle(
                  fontSize: 13.5,
                  fontWeight: FontWeight.w600,
                  color: _Palette.textPrimary,
                ),
              ),
              Text(
                subtitle,
                maxLines: 1,
                overflow: TextOverflow.ellipsis,
                style: const TextStyle(
                  fontSize: 11.5,
                  color: _Palette.textSecondary,
                ),
              ),
            ],
          ),
        ),
        Icon(
          ok ? Icons.check_circle_rounded : Icons.error_outline_rounded,
          color: color,
          size: 20,
        ),
      ],
    );
  }
}

class _PillBadge extends StatelessWidget {
  final String label;
  final bool ok;
  final Color? activeColor;

  const _PillBadge({
    required this.label,
    required this.ok,
    this.activeColor,
  });

  @override
  Widget build(BuildContext context) {
    final color = ok ? (activeColor ?? _Palette.emerald) : _Palette.textMuted;
    return Container(
      padding: const EdgeInsets.symmetric(horizontal: 10, vertical: 5),
      decoration: BoxDecoration(
        color: color.withValues(alpha: ok ? 0.14 : 0.10),
        borderRadius: BorderRadius.circular(999),
        border: Border.all(color: color.withValues(alpha: ok ? 0.45 : 0.25)),
      ),
      child: Row(
        mainAxisSize: MainAxisSize.min,
        children: [
          Icon(
            ok ? Icons.check_circle_rounded : Icons.circle_outlined,
            size: 12,
            color: color,
          ),
          const SizedBox(width: 5),
          Text(
            label,
            style: TextStyle(
              fontSize: 11,
              fontWeight: FontWeight.w600,
              color: ok ? _Palette.textPrimary : _Palette.textSecondary,
            ),
          ),
        ],
      ),
    );
  }
}

class _ErrorBanner extends StatelessWidget {
  final String message;
  final VoidCallback onDismiss;

  const _ErrorBanner({required this.message, required this.onDismiss});

  @override
  Widget build(BuildContext context) {
    return Container(
      padding: const EdgeInsets.symmetric(horizontal: 12, vertical: 10),
      decoration: BoxDecoration(
        color: _Palette.crimson.withValues(alpha: 0.16),
        borderRadius: BorderRadius.circular(14),
        border: Border.all(color: _Palette.crimson.withValues(alpha: 0.45)),
      ),
      child: Row(
        children: [
          const Icon(
            Icons.warning_rounded,
            color: _Palette.crimson,
            size: 19,
          ),
          const SizedBox(width: 10),
          Expanded(
            child: Text(
              message,
              style: const TextStyle(color: Color(0xFFFFE4E6), fontSize: 12),
            ),
          ),
          IconButton(
            visualDensity: VisualDensity.compact,
            onPressed: onDismiss,
            icon: const Icon(
              Icons.close_rounded,
              size: 16,
              color: Color(0xFFFDA4AF),
            ),
          ),
        ],
      ),
    );
  }
}

class _HistoryCard extends StatelessWidget {
  final List<DetectionResult> history;
  final VoidCallback onClear;

  const _HistoryCard({required this.history, required this.onClear});

  @override
  Widget build(BuildContext context) {
    return _GlassCard(
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.start,
        children: [
          Row(
            children: [
              const Icon(
                Icons.timeline_rounded,
                color: _Palette.cyan,
                size: 18,
              ),
              const SizedBox(width: 8),
              const Expanded(
                child: Text(
                  'Live Analysis Feed',
                  style: TextStyle(
                    fontSize: 14,
                    fontWeight: FontWeight.w700,
                    color: _Palette.textPrimary,
                  ),
                ),
              ),
              if (history.isNotEmpty)
                TextButton(
                  onPressed: onClear,
                  style: TextButton.styleFrom(
                    foregroundColor: _Palette.textSecondary,
                    visualDensity: VisualDensity.compact,
                  ),
                  child: const Text('Clear', style: TextStyle(fontSize: 12)),
                ),
            ],
          ),
          const SizedBox(height: 8),
          if (history.isEmpty)
            const Padding(
              padding: EdgeInsets.symmetric(vertical: 18),
              child: Center(
                child: Column(
                  children: [
                    Icon(
                      Icons.graphic_eq_rounded,
                      size: 28,
                      color: Color(0xFF334155),
                    ),
                    SizedBox(height: 8),
                    Text(
                      'No call segments analyzed yet',
                      style: TextStyle(
                        fontSize: 12.5,
                        fontWeight: FontWeight.w600,
                        color: _Palette.textSecondary,
                      ),
                    ),
                    SizedBox(height: 2),
                    Text(
                      'Updates every 1.0s over a 3.0s speech window',
                      style: TextStyle(
                        fontSize: 11,
                        color: _Palette.textMuted,
                      ),
                    ),
                  ],
                ),
              ),
            )
          else
            ConstrainedBox(
              constraints: const BoxConstraints(maxHeight: 240),
              child: ListView.separated(
                shrinkWrap: true,
                physics: const BouncingScrollPhysics(),
                itemCount: history.length,
                separatorBuilder: (_, _) => const SizedBox(height: 8),
                itemBuilder: (context, index) {
                  final item = history[index];
                  final color = switch (item.label) {
                    'DEEPFAKE' => _Palette.crimson,
                    'REAL' => _Palette.emerald,
                    'SILENCE' => _Palette.amber,
                    _ => _Palette.textSecondary,
                  };
                  return Container(
                    padding: const EdgeInsets.symmetric(
                      horizontal: 10,
                      vertical: 8,
                    ),
                    decoration: BoxDecoration(
                      color: const Color(0xFF060A14).withValues(alpha: 0.65),
                      borderRadius: BorderRadius.circular(12),
                      border: Border.all(
                        color: const Color(0xFF1E293B),
                      ),
                    ),
                    child: Row(
                      children: [
                        Container(
                          width: 4,
                          height: 24,
                          decoration: BoxDecoration(
                            color: color,
                            borderRadius: BorderRadius.circular(999),
                          ),
                        ),
                        const SizedBox(width: 10),
                        Text(
                          item.formattedTime,
                          style: const TextStyle(
                            fontFamily: 'monospace',
                            fontSize: 11,
                            color: _Palette.textMuted,
                          ),
                        ),
                        const SizedBox(width: 10),
                        Text(
                          item.label,
                          style: TextStyle(
                            fontSize: 11.5,
                            fontWeight: FontWeight.w800,
                            letterSpacing: 0.5,
                            color: color,
                          ),
                        ),
                        const Spacer(),
                        if (item.latencyMs != null && item.latencyMs! > 0)
                          Padding(
                            padding: const EdgeInsets.only(right: 10),
                            child: Text(
                              '${item.latencyMs}ms',
                              style: const TextStyle(
                                fontFamily: 'monospace',
                                fontSize: 10,
                                color: _Palette.textMuted,
                              ),
                            ),
                          ),
                        Container(
                          padding: const EdgeInsets.symmetric(
                            horizontal: 8,
                            vertical: 3,
                          ),
                          decoration: BoxDecoration(
                            color: color.withValues(alpha: 0.14),
                            borderRadius: BorderRadius.circular(999),
                          ),
                          child: Text(
                            '${(item.score * 100).toStringAsFixed(1)}%',
                            style: TextStyle(
                              fontFamily: 'monospace',
                              fontSize: 11.5,
                              fontWeight: FontWeight.w700,
                              color: color,
                            ),
                          ),
                        ),
                      ],
                    ),
                  );
                },
              ),
            ),
        ],
      ),
    );
  }
}

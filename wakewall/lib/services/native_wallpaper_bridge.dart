import 'package:flutter/services.dart';

// Wraps the MethodChannel so the controller never deals with raw platform calls.
class NativeWallpaperBridge {
  static const _channel = MethodChannel('com.sprecious.wakewall/control');
  ValueChanged<ImportProgress>? _onImageImportProgress;
  VoidCallback? _onFileOperationStarted;
  VoidCallback? _onAutomaticRotation;

  void setAutomaticRotationListener(VoidCallback? listener) {
    _onAutomaticRotation = listener;
    if (listener != null) _installCallbackHandler();
  }

  void setImageImportProgressListener(ValueChanged<ImportProgress>? listener) {
    _onImageImportProgress = listener;
    if (listener != null) _installCallbackHandler();
  }

  void setFileOperationStartedListener(VoidCallback? listener) {
    _onFileOperationStarted = listener;
    if (listener != null) _installCallbackHandler();
  }

  void _installCallbackHandler() {
    // Android uses callbacks for long operations that start after a system picker closes.
    _channel.setMethodCallHandler((call) async {
      switch (call.method) {
        case 'imageImportStarted':
        case 'imageImportProgress':
          final arguments = Map<Object?, Object?>.from(call.arguments as Map);
          _onImageImportProgress?.call(
            ImportProgress(
              completed: (arguments['completed'] as num?)?.toInt() ?? 0,
              total: (arguments['total'] as num?)?.toInt() ?? 0,
            ),
          );
        case 'fileOperationStarted':
          _onFileOperationStarted?.call();
        case 'automaticRotation':
          _onAutomaticRotation?.call();
      }
    });
  }

  Future<void> openWallpaperPicker() async {
    await _channel.invokeMethod<void>('openWallpaperPicker');
  }

  Future<bool> claimWallpaperSetupOffer() async {
    return await _channel.invokeMethod<bool>('claimWallpaperSetupOffer') ??
        false;
  }

  Future<int?> showNext() async {
    return _channel.invokeMethod<int>('showNext');
  }

  Future<int?> setCurrent(int index) async {
    return _channel.invokeMethod<int>('setCurrent', {'index': index});
  }

  Future<Uint8List?> mainPreview(String value) {
    return _channel.invokeMethod<Uint8List>('mainPreview', {'value': value});
  }

  Future<Uint8List?> editorPreview(String value) {
    return _channel.invokeMethod<Uint8List>('editorPreview', {'value': value});
  }

  Future<Map<String, Object?>> pickImages() async {
    final result = await _channel.invokeMapMethod<String, Object?>(
      'pickImages',
    );
    return result ?? const {};
  }

  Future<Map<String, Object?>> pickImagesFromFiles() async {
    final result = await _channel.invokeMapMethod<String, Object?>(
      'pickImagesFromFiles',
    );
    return result ?? const {};
  }

  Future<Map<String, Object?>> importNormalizedImages(
    List<Map<String, Object?>> images,
  ) async {
    final result = await _channel.invokeMapMethod<String, Object?>(
      'importNormalizedImages',
      {'images': images},
    );
    return result ?? const {};
  }

  Future<Map<String, Object?>> backup() async {
    final result = await _channel.invokeMapMethod<String, Object?>('backup');
    return result ?? const {};
  }

  Future<Map<String, Object?>> restore() async {
    final result = await _channel.invokeMapMethod<String, Object?>('restore');
    return result ?? const {};
  }

  Future<Map<String, Object?>> removeWallpaper(int index) async {
    final result = await _channel.invokeMapMethod<String, Object?>(
      'removeWallpaper',
      {'index': index},
    );
    return result ?? const {};
  }

  Future<Map<String, Object?>> restoreWallpaper({
    required String value,
    required int index,
    required bool wasSelected,
  }) async {
    final result = await _channel.invokeMapMethod<String, Object?>(
      'restoreWallpaper',
      {'value': value, 'index': index, 'wasSelected': wasSelected},
    );
    return result ?? const {};
  }

  Future<void> finalizeRemoval(String value) async {
    await _channel.invokeMethod<void>('finalizeRemoval', {'value': value});
  }

  Future<void> moveWallpaper(int oldIndex, int newIndex) async {
    await _channel.invokeMethod<void>('moveWallpaper', {
      'oldIndex': oldIndex,
      'newIndex': newIndex,
    });
  }

  Future<void> updateSettings({
    required bool paused,
    required bool shuffle,
    required String fit,
    required String themeMode,
    required bool wallpaperScrolling,
    required bool ultraHighResolutionMode,
    required String rotationMode,
    required int rotationIntervalSeconds,
    required String wallpaperGesture,
    required String wallpaperTapScreen,
  }) async {
    await _channel.invokeMethod<void>('updateSettings', {
      'paused': paused,
      'shuffle': shuffle,
      'fit': fit,
      'themeMode': themeMode,
      'wallpaperScrolling': wallpaperScrolling,
      'ultraHighResolutionMode': ultraHighResolutionMode,
      'rotationMode': rotationMode,
      'rotationIntervalSeconds': rotationIntervalSeconds,
      'wallpaperGesture': wallpaperGesture,
      'wallpaperTapScreen': wallpaperTapScreen,
    });
  }

  Future<Map<String, Object?>> updateCrop({
    required int index,
    required double scale,
    required double offsetX,
    required double offsetY,
    required String displayMode,
    required int fitBackgroundColor,
    required int rotationQuarterTurns,
  }) async {
    final result = await _channel
        .invokeMapMethod<String, Object?>('updateCrop', {
          'index': index,
          'scale': scale,
          'offsetX': offsetX,
          'offsetY': offsetY,
          'displayMode': displayMode,
          'fitBackgroundColor': fitBackgroundColor,
          'rotationQuarterTurns': rotationQuarterTurns,
        });
    return result ?? const {};
  }

  Future<void> updatePhotoSource(String source) async {
    await _channel.invokeMethod<void>('updatePhotoSource', {'source': source});
  }

  Future<Map<String, Object?>> createAlbum(String name) async =>
      await _channel.invokeMapMethod<String, Object?>('createAlbum', {
        'name': name,
      }) ??
      const {};

  Future<Map<String, Object?>> renameAlbum(String id, String name) async =>
      await _channel.invokeMapMethod<String, Object?>('renameAlbum', {
        'id': id,
        'name': name,
      }) ??
      const {};

  Future<Map<String, Object?>> deleteAlbum(
    String id, {
    required bool deleteExclusiveWallpapers,
  }) async =>
      await _channel.invokeMapMethod<String, Object?>('deleteAlbum', {
        'id': id,
        'deleteExclusiveWallpapers': deleteExclusiveWallpapers,
      }) ??
      const {};

  Future<Map<String, Object?>> setActiveAlbums(Set<String> ids) async =>
      await _channel.invokeMapMethod<String, Object?>('setActiveAlbums', {
        'ids': ids.toList(),
      }) ??
      const {};

  Future<Map<String, Object?>> updateWallpaperAlbums(
    String value,
    Set<String> ids,
  ) async =>
      await _channel.invokeMapMethod<String, Object?>('updateWallpaperAlbums', {
        'value': value,
        'ids': ids.toList(),
      }) ??
      const {};

  Future<Map<String, Object?>> updateImportAlbumPreference(
    bool ask,
    Set<String> ids,
  ) async =>
      await _channel.invokeMapMethod<String, Object?>(
        'updateImportAlbumPreference',
        {'ask': ask, 'ids': ids.toList()},
      ) ??
      const {};

  Future<Map<String, Object?>> configuration() async {
    final result = await _channel.invokeMapMethod<String, Object?>(
      'configuration',
    );
    return result ?? const {};
  }

  Future<Map<String, Object?>> state() async {
    return Map<String, Object?>.from(
      await _channel.invokeMethod<Map<Object?, Object?>>('state') ?? const {},
    );
  }
}

class ImportProgress {
  const ImportProgress({required this.completed, required this.total});

  final int completed;
  final int total;
}

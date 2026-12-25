import 'package:flutter/material.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:wakewall/app.dart';
import 'package:wakewall/controllers/wakewall_controller.dart';
import 'package:wakewall/models/wallpaper.dart';
import 'package:wakewall/services/native_wallpaper_bridge.dart';

void main() {
  testWidgets(
    'timer is opt-in, custom intervals persist, and cancelling changes nothing',
    (tester) async {
      final bridge = TimedSettingsBridge();
      final controller = WakeWallController(bridge: bridge);
      await tester.pumpWidget(WakeWallApp(controller: controller));
      await tester.pumpAndSettle();
      await tester.tap(find.byTooltip('Settings'));
      await tester.pumpAndSettle();
      expect(controller.rotationMode, RotationMode.screenOff);
      expect(find.byKey(const ValueKey('rotation-interval')), findsNothing);
      await tester.tap(find.text('Periodic'));
      await tester.pumpAndSettle();
      expect(bridge.mode, 'timer');
      final interval = find.byKey(const ValueKey('rotation-interval'));
      await tester.ensureVisible(interval);
      await tester.tap(interval);
      await tester.pumpAndSettle();
      await tester.tap(find.text('5 Minutes'));
      await tester.enterText(
        find.byKey(const ValueKey('rotation-amount')),
        '7',
      );
      await tester.tap(find.text('Apply'));
      await tester.pumpAndSettle();
      expect(bridge.seconds, 420);
      expect(find.text('7 Minutes'), findsOneWidget);

      await tester.tap(interval);
      await tester.pumpAndSettle();
      await tester.tap(find.text('10 Seconds'));
      await tester.tap(find.text('Cancel'));
      await tester.pumpAndSettle();
      expect(bridge.seconds, 420);

      final restored = WakeWallController(bridge: bridge);
      await restored.initialize();
      expect(restored.rotationMode, RotationMode.timer);
      expect(restored.rotationIntervalSeconds, 420);
      restored.dispose();
      await tester.ensureVisible(find.text('On Wake'));
      await tester.pumpAndSettle();
      await tester.tap(find.text('On Wake'));
      await tester.pumpAndSettle();
      expect(bridge.mode, 'screenOff');
      expect(find.byKey(const ValueKey('rotation-interval')), findsNothing);
      expect(bridge.seconds, 420);
    },
  );

  testWidgets(
    'gesture is a third mode and remembers its choice independently of the timer',
    (tester) async {
      final bridge = TimedSettingsBridge()..seconds = 300;
      final controller = WakeWallController(bridge: bridge);
      await tester.pumpWidget(WakeWallApp(controller: controller));
      await tester.pumpAndSettle();
      await tester.tap(find.byTooltip('Settings'));
      await tester.pumpAndSettle();
      expect(find.text('On Wake'), findsOneWidget);
      expect(find.text('Periodic'), findsOneWidget);
      expect(find.text('On Tap'), findsOneWidget);
      expect(find.byKey(const ValueKey('wallpaper-gesture')), findsNothing);
      expect(find.byKey(const ValueKey('wallpaper-tap-screen')), findsNothing);

      await tester.tap(find.text('On Tap'));
      await tester.pumpAndSettle();
      expect(bridge.mode, 'gesture');
      expect(bridge.gesture, 'doubleTap');
      expect(bridge.tapScreen, 'home');
      expect(find.byKey(const ValueKey('rotation-interval')), findsNothing);
      final gestures = find.byKey(const ValueKey('wallpaper-gesture'));
      await tester.ensureVisible(gestures);
      await tester.pumpAndSettle();
      expect(tester.getSize(gestures).height, greaterThanOrEqualTo(48));
      await tester.tap(find.text('Two-Finger Tap'));
      await tester.pumpAndSettle();
      expect(bridge.gesture, 'twoFingerTap');
      final selected = tester.widget<SegmentedButton<WallpaperGesture>>(
        gestures,
      );
      expect(selected.selected, {WallpaperGesture.twoFingerTap});

      final screens = find.byKey(const ValueKey('wallpaper-tap-screen'));
      await tester.ensureVisible(screens);
      await tester.pumpAndSettle();
      for (final screen in ['Lock', 'Both']) {
        await tester.tap(find.text(screen));
        await tester.pumpAndSettle();
        expect(bridge.tapScreen, screen.toLowerCase());
      }

      final restored = WakeWallController(bridge: bridge);
      await restored.initialize();
      expect(restored.rotationMode, RotationMode.gesture);
      expect(restored.wallpaperGesture, WallpaperGesture.twoFingerTap);
      expect(restored.wallpaperTapScreen, WallpaperTapScreen.both);
      restored.dispose();
      await tester.ensureVisible(find.text('Periodic'));
      await tester.pumpAndSettle();
      await tester.tap(find.text('Periodic'));
      await tester.pumpAndSettle();
      expect(bridge.mode, 'timer');
      expect(find.byKey(const ValueKey('wallpaper-gesture')), findsNothing);
      expect(find.byKey(const ValueKey('wallpaper-tap-screen')), findsNothing);
      expect(find.text('5 Minutes'), findsOneWidget);
      await tester.tap(find.text('On Tap'));
      await tester.pumpAndSettle();
      expect(controller.wallpaperGesture, WallpaperGesture.twoFingerTap);
      expect(controller.wallpaperTapScreen, WallpaperTapScreen.both);
      await tester.tap(find.text('On Wake'));
      await tester.pumpAndSettle();
      expect(find.byKey(const ValueKey('wallpaper-gesture')), findsNothing);
      expect(bridge.mode, 'screenOff');
    },
  );

  testWidgets(
    'interval validation rejects unsafe values and accepts five seconds',
    (tester) async {
      final bridge = TimedSettingsBridge()..mode = 'timer';
      await tester.pumpWidget(
        WakeWallApp(controller: WakeWallController(bridge: bridge)),
      );
      await tester.pumpAndSettle();
      await tester.tap(find.byTooltip('Settings'));
      await tester.pumpAndSettle();
      await tester.tap(find.byKey(const ValueKey('rotation-interval')));
      await tester.pumpAndSettle();
      final amount = find.byKey(const ValueKey('rotation-amount'));
      await tester.enterText(amount, '25');
      await tester.tap(find.text('Apply'));
      await tester.pumpAndSettle();
      expect(find.text('Use 5 seconds to 24 hours.'), findsOneWidget);
      expect(bridge.seconds, 3600);
      await tester.tap(find.text('10 Seconds'));
      await tester.enterText(amount, '0');
      await tester.tap(find.text('Apply'));
      await tester.pumpAndSettle();
      expect(find.text('Switch Every'), findsOneWidget);
      await tester.enterText(amount, '5');
      await tester.tap(find.text('Apply'));
      await tester.pumpAndSettle();
      expect(bridge.seconds, 5);
      expect(find.text('5 Seconds'), findsOneWidget);
    },
  );

  const viewports = [
    (name: 'phone gestures', size: Size(412, 892), inset: 24.0),
    (name: 'phone buttons', size: Size(412, 892), inset: 48.0),
    (name: '7-inch tablet', size: Size(606, 1078), inset: 24.0),
    (name: '10-inch tablet', size: Size(823, 1463), inset: 48.0),
    (name: 'short phone', size: Size(360, 560), inset: 48.0),
    (name: 'landscape', size: Size(800, 360), inset: 24.0),
    (name: 'narrow phone', size: Size(320, 640), inset: 24.0),
  ];
  for (final theme in [
    WakeWallThemeMode.light,
    WakeWallThemeMode.dark,
    WakeWallThemeMode.midnight,
  ]) {
    for (final viewport in viewports) {
      testWidgets('rotation settings fit ${viewport.name} in ${theme.name}', (
        tester,
      ) async {
        tester.view.devicePixelRatio = 1;
        tester.view.physicalSize = viewport.size;
        tester.view.padding = FakeViewPadding(bottom: viewport.inset);
        tester.view.viewPadding = FakeViewPadding(bottom: viewport.inset);
        addTearDown(tester.view.reset);
        final bridge = TimedSettingsBridge()
          ..mode = 'timer'
          ..themeMode = theme.name;
        await tester.pumpWidget(
          WakeWallApp(controller: WakeWallController(bridge: bridge)),
        );
        await tester.pumpAndSettle();
        await tester.tap(find.byTooltip('Settings'));
        await tester.pumpAndSettle();
        final interval = find.byKey(const ValueKey('rotation-interval'));
        await tester.ensureVisible(interval);
        await tester.pumpAndSettle();
        expect(tester.getSize(interval).height, greaterThanOrEqualTo(48));
        expect(tester.takeException(), isNull);
        await tester.tap(interval);
        await tester.pumpAndSettle();
        expect(find.text('Switch Every'), findsOneWidget);
        expect(tester.takeException(), isNull);
        await tester.tap(find.text('Cancel'));
        await tester.pumpAndSettle();
        await tester.ensureVisible(find.text('On Tap'));
        await tester.pumpAndSettle();
        await tester.tap(find.text('On Tap'));
        await tester.pumpAndSettle();
        final gestures = find.byKey(const ValueKey('wallpaper-gesture'));
        await tester.ensureVisible(gestures);
        await tester.pumpAndSettle();
        expect(tester.getSize(gestures).height, greaterThanOrEqualTo(48));
        await tester.tap(find.text('Two-Finger Tap'));
        await tester.pumpAndSettle();
        expect(bridge.gesture, 'twoFingerTap');
        final screens = find.byKey(const ValueKey('wallpaper-tap-screen'));
        await tester.ensureVisible(screens);
        await tester.pumpAndSettle();
        expect(tester.getSize(screens).height, greaterThanOrEqualTo(48));
        await tester.tap(find.text('Both'));
        await tester.pumpAndSettle();
        expect(bridge.tapScreen, 'both');
        final privacy = find.byKey(const ValueKey('privacy-policy-action'));
        await tester.ensureVisible(privacy);
        await tester.pumpAndSettle();
        expect(
          tester.getRect(privacy).bottom,
          lessThanOrEqualTo(viewport.size.height - viewport.inset),
        );
        expect(tester.takeException(), isNull);
      });
    }
  }
}

class TimedSettingsBridge extends NativeWallpaperBridge {
  String mode = 'screenOff';
  int seconds = 3600;
  String gesture = 'doubleTap';
  String tapScreen = 'home';
  String themeMode = 'dark';

  @override
  Future<Map<String, Object?>> configuration() async => {
    'wallpapers': <Object?>[],
    'rotationMode': mode,
    'rotationIntervalSeconds': seconds,
    'wallpaperGesture': gesture,
    'wallpaperTapScreen': tapScreen,
    'themeMode': themeMode,
  };

  @override
  Future<Map<String, Object?>> state() => configuration();

  @override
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
    mode = rotationMode;
    seconds = rotationIntervalSeconds;
    gesture = wallpaperGesture;
    tapScreen = wallpaperTapScreen;
    this.themeMode = themeMode;
  }
}

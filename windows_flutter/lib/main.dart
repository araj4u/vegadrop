import 'dart:io';

import 'package:flutter/material.dart';
import 'package:shared_preferences/shared_preferences.dart';

import 'services/windows_integration.dart';
import 'ui/glass_theme.dart';
import 'ui/swift_drop_home.dart';

final ValueNotifier<ThemeMode> appThemeMode =
    ValueNotifier<ThemeMode>(ThemeMode.system);

Future<void> main(List<String> args) async {
  WidgetsFlutterBinding.ensureInitialized();
  final initialFiles = WindowsIntegration.expandFileArgs(args);
  if (initialFiles.isNotEmpty) {
    final forwarded = await WindowsIntegration.tryForwardToExistingInstance(initialFiles);
    if (forwarded) {
      exit(0);
    }
  }
  final prefs = await SharedPreferences.getInstance();
  final saved = prefs.getString('theme_mode') ?? 'auto';
  appThemeMode.value = switch (saved) {
    'light' => ThemeMode.light,
    'dark' => ThemeMode.dark,
    _ => ThemeMode.system,
  };
  runApp(SwiftDropApp(initialFiles: initialFiles));
}

class SwiftDropApp extends StatelessWidget {
  const SwiftDropApp({super.key, this.initialFiles = const []});

  final List<String> initialFiles;

  @override
  Widget build(BuildContext context) {
    return ValueListenableBuilder<ThemeMode>(
      valueListenable: appThemeMode,
      builder: (context, mode, _) {
        return MaterialApp(
          title: 'VegaDrop',
          debugShowCheckedModeBanner: false,
          themeMode: mode,
          theme: ThemeData(
            brightness: Brightness.light,
            colorSchemeSeed: GlassPalette.light.accent,
            fontFamily: 'Segoe UI',
            useMaterial3: true,
          ),
          darkTheme: ThemeData(
            brightness: Brightness.dark,
            colorSchemeSeed: GlassPalette.dark.accent,
            fontFamily: 'Segoe UI',
            useMaterial3: true,
          ),
          home: SwiftDropHome(initialFiles: initialFiles),
        );
      },
    );
  }
}

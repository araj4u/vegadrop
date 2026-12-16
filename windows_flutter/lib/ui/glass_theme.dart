import 'package:flutter/material.dart';

class GlassPalette {
  const GlassPalette({
    required this.isDark,
    required this.backgroundBase,
    required this.blobPrimary,
    required this.blobSecondary,
    required this.blobTertiary,
    required this.glassSurface,
    required this.glassSurfaceElevated,
    required this.glassBorder,
    required this.textPrimary,
    required this.textSecondary,
    required this.accent,
    required this.adbTint,
    required this.wifiTint,
    required this.successTint,
    required this.errorTint,
    required this.segmentTrack,
    required this.segmentThumb,
  });

  final bool isDark;
  final Color backgroundBase;
  final Color blobPrimary;
  final Color blobSecondary;
  final Color blobTertiary;
  final Color glassSurface;
  final Color glassSurfaceElevated;
  final Color glassBorder;
  final Color textPrimary;
  final Color textSecondary;
  final Color accent;
  final Color adbTint;
  final Color wifiTint;
  final Color successTint;
  final Color errorTint;
  final Color segmentTrack;
  final Color segmentThumb;

  static GlassPalette of(BuildContext context) {
    final brightness = Theme.of(context).brightness;
    return brightness == Brightness.dark ? dark : light;
  }

  static const light = GlassPalette(
    isDark: false,
    backgroundBase: Color(0xFFECEDF2),
    blobPrimary: Color(0x44FF6B1A),
    blobSecondary: Color(0x3238BDF8),
    blobTertiary: Color(0x2C34C759),
    glassSurface: Color(0xD8FFFFFF),
    glassSurfaceElevated: Color(0xECFFFFFF),
    glassBorder: Color(0x28FFFFFF),
    textPrimary: Color(0xFF141416),
    textSecondary: Color(0xFF52525B),
    accent: Color(0xFFFF5E1A),
    adbTint: Color(0xFF28CD41),
    wifiTint: Color(0xFFFF5E1A),
    successTint: Color(0xFF28CD41),
    errorTint: Color(0xFFFF3B30),
    segmentTrack: Color(0x18000000),
    segmentThumb: Color(0xFFFFFFFF),
  );

  static const dark = GlassPalette(
    isDark: true,
    backgroundBase: Color(0xFF0A0B0E), // Atmospheric charcoal-obsidian
    blobPrimary: Color(0x46FF6B1A), // Prominent warm Liquid Glass ambient light
    blobSecondary: Color(0x3638BDF8), // Cool cyan-blue ambient balance
    blobTertiary: Color(0x2E30D158), // Subtle emerald ambient depth
    glassSurface: Color(0x9C1F2024), // Smoked translucent charcoal glass
    glassSurfaceElevated: Color(0xB828292E),
    glassBorder: Color(0x44FFFFFF), // Luminous contour rim
    textPrimary: Color(0xFFF5F5F7),
    textSecondary: Color(0xFFB4B4BD),
    accent: Color(0xFFFF6B1A), // Tactile Liquid Glass Orange
    adbTint: Color(0xFF30D158),
    wifiTint: Color(0xFFFF6B1A),
    successTint: Color(0xFF30D158),
    errorTint: Color(0xFFFF453A),
    segmentTrack: Color(0x78151619),
    segmentThumb: Color(0xCC383A40),
  );
}

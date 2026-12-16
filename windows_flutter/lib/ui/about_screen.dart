import 'dart:io';

import 'package:flutter/material.dart';
import 'package:flutter/services.dart';

import 'glass_theme.dart';

const Color _vegaOrange = Color(0xFFFF6B00);
const Color _vegaGreen = Color(0xFF30D158);

class AboutScreen extends StatelessWidget {
  const AboutScreen({super.key});

  Future<void> _openUrl(BuildContext context, String url) async {
    try {
      await Process.run('cmd', ['/c', 'start', '', url], runInShell: false);
    } catch (_) {
      if (context.mounted) {
        ScaffoldMessenger.of(context).showSnackBar(
          const SnackBar(
            content: Text('Could not open link'),
            behavior: SnackBarBehavior.floating,
          ),
        );
      }
    }
  }

  Future<void> _reportViaEmail(BuildContext context) async {
    const subject = '[VegaDrop Bug] v1.0.0 (Windows)';
    final body = 'App Version: v1.0.0 (Build 1)\n'
        'Platform: Windows (${Platform.operatingSystemVersion})\n\n'
        'Describe what happened:\n\n'
        'Steps to reproduce:\n\n';
    final mailUrl =
        'mailto:araj4pro@gmail.com?subject=${Uri.encodeComponent(subject)}&body=${Uri.encodeComponent(body)}';
    await _openUrl(context, mailUrl);
  }

  Future<void> _shareApp(BuildContext context) async {
    await Clipboard.setData(
      const ClipboardData(
        text:
            'Check out VegaDrop — fast, end-to-end encrypted USB + Wi-Fi file transfer for Android & Windows: https://github.com/araj4u/vegadrop/releases',
      ),
    );
    if (context.mounted) {
      ScaffoldMessenger.of(context).showSnackBar(
        const SnackBar(
          content: Text('Share message & release link copied to clipboard'),
          behavior: SnackBarBehavior.floating,
          duration: Duration(seconds: 2),
        ),
      );
    }
  }

  @override
  Widget build(BuildContext context) {
    final palette = GlassPalette.of(context);
    final cardBg = palette.isDark ? const Color(0xFF1C1D22) : Colors.white;
    final cardBorder = palette.isDark
        ? Colors.white.withValues(alpha: 0.14)
        : Colors.black.withValues(alpha: 0.08);

    return Scaffold(
      backgroundColor: palette.backgroundBase,
      body: Container(
        decoration: BoxDecoration(
          gradient: LinearGradient(
            begin: Alignment.topCenter,
            end: Alignment.bottomCenter,
            colors: palette.isDark
                ? const [Color(0xFF101115), Color(0xFF0A0B0E)]
                : const [Color(0xFFF6F7FB), Color(0xFFEBEEF5)],
          ),
        ),
        child: SafeArea(
          child: Center(
            child: ConstrainedBox(
              constraints: const BoxConstraints(maxWidth: 640),
              child: SingleChildScrollView(
                padding: const EdgeInsets.symmetric(horizontal: 20, vertical: 16),
                child: Column(
                  crossAxisAlignment: CrossAxisAlignment.stretch,
                  children: [
                    // Top Bar
                    Row(
                      children: [
                        InkWell(
                          borderRadius: BorderRadius.circular(99),
                          onTap: () => Navigator.of(context).pop(),
                          child: Container(
                            width: 38,
                            height: 38,
                            decoration: BoxDecoration(
                              color: cardBg,
                              shape: BoxShape.circle,
                              border: Border.all(color: cardBorder, width: 0.8),
                            ),
                            child: Icon(
                              Icons.arrow_back_rounded,
                              size: 20,
                              color: palette.textPrimary,
                            ),
                          ),
                        ),
                        const SizedBox(width: 12),
                        Text(
                          'About VegaDrop',
                          style: TextStyle(
                            color: palette.textPrimary,
                            fontSize: 19,
                            fontWeight: FontWeight.w700,
                          ),
                        ),
                      ],
                    ),
                    const SizedBox(height: 16),

                    // 1. App Header Card
                    Container(
                      padding: const EdgeInsets.all(22),
                      decoration: BoxDecoration(
                        color: cardBg,
                        borderRadius: BorderRadius.circular(24),
                        border: Border.all(color: cardBorder, width: 0.9),
                      ),
                      child: Column(
                        children: [
                          Container(
                            width: 72,
                            height: 72,
                            decoration: BoxDecoration(
                              borderRadius: BorderRadius.circular(18),
                              boxShadow: [
                                BoxShadow(
                                  color: _vegaOrange.withValues(alpha: 0.28),
                                  blurRadius: 18,
                                  offset: const Offset(0, 6),
                                ),
                              ],
                            ),
                            child: ClipRRect(
                              borderRadius: BorderRadius.circular(18),
                              child: Image.asset(
                                'assets/vegadrop_icon.png',
                                fit: BoxFit.cover,
                              ),
                            ),
                          ),
                          const SizedBox(height: 12),
                          Text(
                            'VegaDrop',
                            style: TextStyle(
                              color: palette.textPrimary,
                              fontSize: 23,
                              fontWeight: FontWeight.w800,
                              letterSpacing: -0.4,
                            ),
                          ),
                          const SizedBox(height: 4),
                          Text(
                            'Dual-Channel USB + Wi-Fi File Transfer',
                            textAlign: TextAlign.center,
                            style: TextStyle(
                              color: palette.textSecondary,
                              fontSize: 13,
                            ),
                          ),
                          const SizedBox(height: 10),
                          Container(
                            padding: const EdgeInsets.symmetric(
                              horizontal: 12,
                              vertical: 4,
                            ),
                            decoration: BoxDecoration(
                              color: _vegaOrange.withValues(alpha: 0.16),
                              borderRadius: BorderRadius.circular(99),
                              border: Border.all(
                                color: _vegaOrange.withValues(alpha: 0.50),
                                width: 0.85,
                              ),
                            ),
                            child: const Text(
                              'v1.0.0 (Build 1)',
                              style: TextStyle(
                                color: _vegaOrange,
                                fontSize: 12,
                                fontWeight: FontWeight.w700,
                              ),
                            ),
                          ),
                        ],
                      ),
                    ),
                    const SizedBox(height: 14),

                    // 2. Developer Card
                    Container(
                      padding: const EdgeInsets.all(18),
                      decoration: BoxDecoration(
                        color: cardBg,
                        borderRadius: BorderRadius.circular(22),
                        border: Border.all(color: cardBorder, width: 0.9),
                      ),
                      child: Column(
                        crossAxisAlignment: CrossAxisAlignment.start,
                        children: [
                          Row(
                            children: [
                              Container(
                                width: 36,
                                height: 36,
                                decoration: BoxDecoration(
                                  color: _vegaOrange.withValues(alpha: 0.16),
                                  shape: BoxShape.circle,
                                ),
                                child: const Icon(
                                  Icons.person_rounded,
                                  color: _vegaOrange,
                                  size: 19,
                                ),
                              ),
                              const SizedBox(width: 10),
                              Column(
                                crossAxisAlignment: CrossAxisAlignment.start,
                                children: [
                                  Text(
                                    'Built by Alok Raj',
                                    style: TextStyle(
                                      color: palette.textPrimary,
                                      fontSize: 15.5,
                                      fontWeight: FontWeight.w700,
                                    ),
                                  ),
                                  const Text(
                                    'Developer',
                                    style: TextStyle(
                                      color: _vegaOrange,
                                      fontSize: 11.5,
                                      fontWeight: FontWeight.w600,
                                    ),
                                  ),
                                ],
                              ),
                            ],
                          ),
                          const SizedBox(height: 10),
                          Text(
                            'Indie developer building fast, zero-bloat utilities for Android & Windows.',
                            style: TextStyle(
                              color: palette.textSecondary,
                              fontSize: 13,
                              height: 1.4,
                            ),
                          ),
                          const SizedBox(height: 14),
                          Wrap(
                            spacing: 8,
                            runSpacing: 8,
                            children: [
                              _AboutPillButton(
                                label: 'GitHub',
                                icon: Icons.code_rounded,
                                tint: _vegaOrange,
                                onTap: () => _openUrl(
                                  context,
                                  'https://github.com/araj4u/vegadrop',
                                ),
                              ),
                              _AboutPillButton(
                                label: 'Releases / Android App',
                                icon: Icons.download_rounded,
                                tint: _vegaGreen,
                                onTap: () => _openUrl(
                                  context,
                                  'https://github.com/araj4u/vegadrop/releases',
                                ),
                              ),
                              _AboutPillButton(
                                label: 'X (@araj4peace)',
                                icon: Icons.open_in_new_rounded,
                                tint: _vegaOrange,
                                onTap: () => _openUrl(
                                  context,
                                  'https://x.com/araj4peace',
                                ),
                              ),
                            ],
                          ),
                        ],
                      ),
                    ),
                    const SizedBox(height: 14),

                    // 3. Privacy & Architecture Guarantee Card
                    Container(
                      padding: const EdgeInsets.all(16),
                      decoration: BoxDecoration(
                        color: _vegaGreen.withValues(
                          alpha: palette.isDark ? 0.10 : 0.08,
                        ),
                        borderRadius: BorderRadius.circular(22),
                        border: Border.all(
                          color: _vegaGreen.withValues(alpha: 0.42),
                          width: 0.9,
                        ),
                      ),
                      child: Row(
                        children: [
                          Container(
                            width: 38,
                            height: 38,
                            decoration: BoxDecoration(
                              color: _vegaGreen.withValues(alpha: 0.18),
                              shape: BoxShape.circle,
                            ),
                            child: const Icon(
                              Icons.verified_user_rounded,
                              color: _vegaGreen,
                              size: 20,
                            ),
                          ),
                          const SizedBox(width: 12),
                          Expanded(
                            child: Column(
                              crossAxisAlignment: CrossAxisAlignment.start,
                              children: [
                                Text(
                                  'Privacy & Security Guarantee',
                                  style: TextStyle(
                                    color: palette.textPrimary,
                                    fontSize: 14,
                                    fontWeight: FontWeight.w700,
                                  ),
                                ),
                                const SizedBox(height: 3),
                                Text(
                                  '100% Local Peer-to-Peer • End-to-End Encrypted by Default • Zero Cloud Uploads • No Tracking.',
                                  style: TextStyle(
                                    color: palette.isDark
                                        ? const Color(0xFFA8F5BF)
                                        : const Color(0xFF146C32),
                                    fontSize: 12,
                                    fontWeight: FontWeight.w600,
                                    height: 1.4,
                                  ),
                                ),
                              ],
                            ),
                          ),
                        ],
                      ),
                    ),
                    const SizedBox(height: 14),

                    // 3b. Expandable How Fusion Mode Works Card
                    _FusionHowItWorksCard(
                      cardBg: cardBg,
                      cardBorder: cardBorder,
                    ),
                    const SizedBox(height: 14),

                    // 4. Support & Feedback
                    Container(
                      padding: const EdgeInsets.all(18),
                      decoration: BoxDecoration(
                        color: cardBg,
                        borderRadius: BorderRadius.circular(22),
                        border: Border.all(color: cardBorder, width: 0.9),
                      ),
                      child: Column(
                        crossAxisAlignment: CrossAxisAlignment.start,
                        children: [
                          Text(
                            'Support & Feedback',
                            style: TextStyle(
                              color: palette.textPrimary,
                              fontSize: 15,
                              fontWeight: FontWeight.w700,
                            ),
                          ),
                          const SizedBox(height: 10),
                          _AboutActionRow(
                            label: 'Report via Email',
                            subtitle: 'Includes Windows OS diagnostics',
                            icon: Icons.email_rounded,
                            tint: _vegaOrange,
                            onTap: () => _reportViaEmail(context),
                          ),
                          const SizedBox(height: 10),
                          _AboutActionRow(
                            label: 'Report on GitHub',
                            subtitle: 'Open a bug report issue',
                            icon: Icons.bug_report_rounded,
                            tint: _vegaOrange,
                            onTap: () => _openUrl(
                              context,
                              'https://github.com/araj4u/vegadrop/issues/new?labels=bug&title=Bug+Report',
                            ),
                          ),
                          const SizedBox(height: 10),
                          _AboutActionRow(
                            label: 'Share VegaDrop',
                            subtitle: 'Copy release download link to clipboard',
                            icon: Icons.share_rounded,
                            tint: _vegaGreen,
                            onTap: () => _shareApp(context),
                          ),
                        ],
                      ),
                    ),
                    const SizedBox(height: 16),

                    // 5. Footer
                    Text(
                      'Open-source under GNU GPLv3 • Made for ultra-fast local transfers',
                      textAlign: TextAlign.center,
                      style: TextStyle(
                        color: palette.textSecondary,
                        fontSize: 11.5,
                      ),
                    ),
                    const SizedBox(height: 8),
                  ],
                ),
              ),
            ),
          ),
        ),
      ),
    );
  }
}

class _AboutPillButton extends StatelessWidget {
  const _AboutPillButton({
    required this.label,
    required this.icon,
    required this.tint,
    required this.onTap,
  });

  final String label;
  final IconData icon;
  final Color tint;
  final VoidCallback onTap;

  @override
  Widget build(BuildContext context) {
    return InkWell(
      borderRadius: BorderRadius.circular(99),
      onTap: onTap,
      child: Container(
        padding: const EdgeInsets.symmetric(horizontal: 12, vertical: 7),
        decoration: BoxDecoration(
          color: tint.withValues(alpha: 0.14),
          borderRadius: BorderRadius.circular(99),
          border: Border.all(
            color: tint.withValues(alpha: 0.48),
            width: 0.85,
          ),
        ),
        child: Row(
          mainAxisSize: MainAxisSize.min,
          children: [
            Icon(icon, size: 15, color: tint),
            const SizedBox(width: 6),
            Text(
              label,
              style: TextStyle(
                color: tint,
                fontSize: 12,
                fontWeight: FontWeight.w700,
              ),
            ),
          ],
        ),
      ),
    );
  }
}

class _AboutActionRow extends StatelessWidget {
  const _AboutActionRow({
    required this.label,
    required this.subtitle,
    required this.icon,
    required this.tint,
    required this.onTap,
  });

  final String label;
  final String subtitle;
  final IconData icon;
  final Color tint;
  final VoidCallback onTap;

  @override
  Widget build(BuildContext context) {
    final palette = GlassPalette.of(context);
    return InkWell(
      borderRadius: BorderRadius.circular(14),
      onTap: onTap,
      child: Container(
        padding: const EdgeInsets.symmetric(horizontal: 12, vertical: 11),
        decoration: BoxDecoration(
          color: palette.isDark
              ? const Color(0xFF25262C)
              : const Color(0xFFF3F4F8),
          borderRadius: BorderRadius.circular(14),
          border: Border.all(
            color: palette.isDark
                ? Colors.white.withValues(alpha: 0.08)
                : Colors.black.withValues(alpha: 0.05),
            width: 0.7,
          ),
        ),
        child: Row(
          children: [
            Container(
              width: 34,
              height: 34,
              decoration: BoxDecoration(
                color: tint.withValues(alpha: 0.16),
                shape: BoxShape.circle,
              ),
              child: Icon(icon, size: 18, color: tint),
            ),
            const SizedBox(width: 12),
            Expanded(
              child: Column(
                crossAxisAlignment: CrossAxisAlignment.start,
                children: [
                  Text(
                    label,
                    style: TextStyle(
                      color: palette.textPrimary,
                      fontSize: 13.5,
                      fontWeight: FontWeight.w600,
                    ),
                  ),
                  Text(
                    subtitle,
                    style: TextStyle(
                      color: palette.textSecondary,
                      fontSize: 11.5,
                    ),
                  ),
                ],
              ),
            ),
            Icon(
              Icons.open_in_new_rounded,
              size: 16,
              color: palette.textSecondary,
            ),
          ],
        ),
      ),
    );
  }
}

enum TransportInfoKind { fusion, wifi, usb }

class _FusionHowItWorksCard extends StatefulWidget {
  const _FusionHowItWorksCard({
    required this.cardBg,
    required this.cardBorder,
  });

  final Color cardBg;
  final Color cardBorder;

  @override
  State<_FusionHowItWorksCard> createState() => _FusionHowItWorksCardState();
}

class _FusionHowItWorksCardState extends State<_FusionHowItWorksCard> {
  bool _expanded = false;

  @override
  Widget build(BuildContext context) {
    final palette = GlassPalette.of(context);
    return Container(
      padding: const EdgeInsets.all(16),
      decoration: BoxDecoration(
        color: widget.cardBg,
        borderRadius: BorderRadius.circular(22),
        border: Border.all(color: widget.cardBorder, width: 0.9),
      ),
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.start,
        children: [
          InkWell(
            borderRadius: BorderRadius.circular(14),
            onTap: () => setState(() => _expanded = !_expanded),
            child: Row(
              children: [
                Container(
                  width: 36,
                  height: 36,
                  decoration: BoxDecoration(
                    color: _vegaOrange.withValues(alpha: 0.16),
                    shape: BoxShape.circle,
                  ),
                  child: const Icon(
                    Icons.bolt_rounded,
                    color: _vegaOrange,
                    size: 20,
                  ),
                ),
                const SizedBox(width: 12),
                Expanded(
                  child: Column(
                    crossAxisAlignment: CrossAxisAlignment.start,
                    children: [
                      Text(
                        '⚡ How Fusion Mode Works',
                        style: TextStyle(
                          color: palette.textPrimary,
                          fontSize: 14,
                          fontWeight: FontWeight.w700,
                        ),
                      ),
                      Text(
                        _expanded
                            ? 'Tap to collapse'
                            : 'Dual USB + Wi-Fi chunk splitting',
                        style: TextStyle(
                          color: palette.textSecondary,
                          fontSize: 11.5,
                        ),
                      ),
                    ],
                  ),
                ),
                Icon(
                  _expanded
                      ? Icons.expand_less_rounded
                      : Icons.expand_more_rounded,
                  color: palette.textSecondary,
                ),
              ],
            ),
          ),
          AnimatedCrossFade(
            duration: const Duration(milliseconds: 220),
            crossFadeState: _expanded
                ? CrossFadeState.showSecond
                : CrossFadeState.showFirst,
            firstChild: const SizedBox.shrink(),
            secondChild: const Padding(
              padding: EdgeInsets.only(top: 12),
              child: TransportModeExplanationContent(
                kind: TransportInfoKind.fusion,
                showHeader: false,
              ),
            ),
          ),
        ],
      ),
    );
  }
}

class TransportModeExplanationContent extends StatelessWidget {
  const TransportModeExplanationContent({
    super.key,
    required this.kind,
    this.showHeader = true,
  });

  final TransportInfoKind kind;
  final bool showHeader;

  @override
  Widget build(BuildContext context) {
    final palette = GlassPalette.of(context);
    final (title, icon, accent, steps, tip) = switch (kind) {
      TransportInfoKind.fusion => (
          '⚡ How Fusion Mode Works',
          Icons.bolt_rounded,
          _vegaOrange,
          const [
            (
              '1. Parallel Encrypted Splitting',
              'VegaDrop splits your file into mTLS 1.3 encrypted chunks and dispatches them across USB and Wi-Fi at the same time.',
            ),
            (
              '2. Bypass Single-Link Limits (100+ MB/s)',
              'Combines USB bandwidth with multi-stream Wi-Fi simultaneously so neither connection bottlenecks large transfers.',
            ),
            (
              '3. Seamless Auto-Fallback',
              'If the USB cable loosens or Wi-Fi drops mid-transfer, remaining chunks automatically continue on the surviving link.',
            ),
          ],
          'Quick Setup Tip: Enable USB Tethering and connect both devices to the same Wi-Fi or Hotspot. VegaDrop auto-engages Fusion when both links are ready.',
        ),
      TransportInfoKind.wifi => (
          '📶 How Wi-Fi Mode Works',
          Icons.wifi_rounded,
          _vegaOrange,
          const [
            (
              '1. Direct Local Peer-to-Peer',
              'Transfers run directly over your local Wi-Fi or hotspot without touching the internet or cloud servers.',
            ),
            (
              '2. Multi-Stream mTLS 1.3',
              'Opens parallel mutual-TLS 1.3 streams to maximize wireless throughput while keeping every chunk encrypted.',
            ),
            (
              '3. Auto-Upgrades to Fusion',
              'Plug in a USB cable anytime and VegaDrop automatically detects it to engage dual-channel Fusion mode.',
            ),
          ],
          'Quick Setup Tip: Connect both devices to the same Wi-Fi network or mobile hotspot for fast wireless speeds.',
        ),
      TransportInfoKind.usb => (
          'How USB Mode Works',
          Icons.usb_rounded,
          _vegaGreen,
          const [
            (
              '1. Direct Cable Tunnel (127.0.0.1)',
              'Routes mTLS 1.3 encrypted traffic directly over your USB cable via ADB or USB Tethering—zero Wi-Fi required.',
            ),
            (
              '2. Ultra-Stable Wired Link',
              'Avoids wireless interference and router congestion, ideal for huge files or offline environments.',
            ),
            (
              '3. Auto-Upgrades to Fusion',
              'Connect both devices to Wi-Fi anytime and VegaDrop combines USB + Wi-Fi for maximum Fusion speed.',
            ),
          ],
          'Quick Setup Tip: Connect a USB cable and enable USB Tethering (or USB Debugging). Tap USB Ready if prompted.',
        ),
    };

    return Column(
      mainAxisSize: MainAxisSize.min,
      crossAxisAlignment: CrossAxisAlignment.start,
      children: [
        if (showHeader) ...[
          Row(
            children: [
              Container(
                width: 34,
                height: 34,
                decoration: BoxDecoration(
                  color: accent.withValues(alpha: 0.16),
                  shape: BoxShape.circle,
                ),
                child: Icon(icon, color: accent, size: 19),
              ),
              const SizedBox(width: 10),
              Expanded(
                child: Text(
                  title,
                  style: TextStyle(
                    color: palette.textPrimary,
                    fontSize: 16.5,
                    fontWeight: FontWeight.w700,
                  ),
                ),
              ),
            ],
          ),
          const SizedBox(height: 12),
        ],
        for (final (stepTitle, stepDesc) in steps) ...[
          Container(
            width: double.infinity,
            padding: const EdgeInsets.symmetric(horizontal: 12, vertical: 10),
            decoration: BoxDecoration(
              color: palette.isDark
                  ? const Color(0xFF25262C)
                  : const Color(0xFFF3F4F8),
              borderRadius: BorderRadius.circular(14),
            ),
            child: Column(
              crossAxisAlignment: CrossAxisAlignment.start,
              children: [
                Text(
                  stepTitle,
                  style: TextStyle(
                    color: accent,
                    fontSize: 13,
                    fontWeight: FontWeight.w700,
                  ),
                ),
                const SizedBox(height: 3),
                Text(
                  stepDesc,
                  style: TextStyle(
                    color: palette.textSecondary,
                    fontSize: 12,
                    height: 1.4,
                  ),
                ),
              ],
            ),
          ),
          const SizedBox(height: 8),
        ],
        Container(
          width: double.infinity,
          padding: const EdgeInsets.symmetric(horizontal: 12, vertical: 10),
          decoration: BoxDecoration(
            color: _vegaGreen.withValues(alpha: palette.isDark ? 0.12 : 0.09),
            borderRadius: BorderRadius.circular(14),
            border: Border.all(
              color: _vegaGreen.withValues(alpha: 0.40),
              width: 0.8,
            ),
          ),
          child: Text(
            tip,
            style: TextStyle(
              color: palette.isDark
                  ? const Color(0xFFA8F5BF)
                  : const Color(0xFF146C32),
              fontSize: 11.5,
              fontWeight: FontWeight.w600,
              height: 1.4,
            ),
          ),
        ),
      ],
    );
  }
}

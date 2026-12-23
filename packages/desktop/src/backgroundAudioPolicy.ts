export interface CommandLineLike {
  appendSwitch(name: string, value?: string): void;
  getSwitchValue(name: string): string;
}

/**
 * Configure Chromium flags before `app.whenReady()` so minimizing or occluding
 * the Electron window on Windows/macOS/Linux does not throttle or suspend the
 * Web Audio / WebRTC voice pipeline.
 */
export function applyBackgroundAudioSwitches(
  commandLine: CommandLineLike,
  platform: NodeJS.Platform,
): void {
  commandLine.appendSwitch('disable-renderer-backgrounding');
  commandLine.appendSwitch('disable-background-timer-throttling');
  commandLine.appendSwitch('disable-backgrounding-occluded-windows');
  commandLine.appendSwitch('autoplay-policy', 'no-user-gesture-required');

  if (platform === 'win32') {
    const existing = commandLine.getSwitchValue('disable-features');
    const features = existing
      ? existing.split(',').map((f) => f.trim()).filter(Boolean)
      : [];
    if (!features.includes('CalculateNativeWinOcclusion')) {
      features.push('CalculateNativeWinOcclusion');
      commandLine.appendSwitch('disable-features', features.join(','));
    }
  }
}

/**
 * Renderer-side safeguard executed on window minimize/hide/restore transitions.
 * If Chromium paused a muted WebRTC keep-alive `<audio>` element during a
 * visibility transition, immediately kick `play()` again so remote voice tracks
 * continue decoding regardless of server web bundle version.
 */
export const AUDIO_KEEPALIVE_RECOVERY_SCRIPT = `(() => {
  try {
    const els = document.querySelectorAll('audio[data-backspace="keepalive"]');
    for (const el of els) {
      const stream = el.srcObject;
      if (!stream || typeof stream.getAudioTracks !== 'function') continue;
      const hasLive = stream.getAudioTracks().some((t) => t && t.readyState === 'live');
      if (hasLive && el.paused) {
        const p = el.play();
        if (p && typeof p.catch === 'function') p.catch(() => {});
      }
    }
  } catch {}
})();`;

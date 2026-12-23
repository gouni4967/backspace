import { describe, expect, it } from 'vitest';
import {
  applyBackgroundAudioSwitches,
  AUDIO_KEEPALIVE_RECOVERY_SCRIPT,
  type CommandLineLike,
} from './backgroundAudioPolicy';

function createFakeCommandLine(initial: Record<string, string> = {}): CommandLineLike & {
  switches: Map<string, string>;
} {
  const switches = new Map<string, string>(Object.entries(initial));
  return {
    switches,
    appendSwitch(name: string, value = '') {
      switches.set(name, value);
    },
    getSwitchValue(name: string) {
      return switches.get(name) ?? '';
    },
  };
}

describe('applyBackgroundAudioSwitches', () => {
  it('disables renderer throttling, occlusion, and autoplay blocking on Windows', () => {
    const cli = createFakeCommandLine();
    applyBackgroundAudioSwitches(cli, 'win32');

    expect(cli.switches.has('disable-renderer-backgrounding')).toBe(true);
    expect(cli.switches.has('disable-background-timer-throttling')).toBe(true);
    expect(cli.switches.has('disable-backgrounding-occluded-windows')).toBe(true);
    expect(cli.switches.get('autoplay-policy')).toBe('no-user-gesture-required');
    expect(cli.switches.get('disable-features')).toBe('CalculateNativeWinOcclusion');
  });

  it('preserves existing disable-features entries without duplicating CalculateNativeWinOcclusion', () => {
    const cli = createFakeCommandLine({ 'disable-features': 'FooFeature,BarFeature' });
    applyBackgroundAudioSwitches(cli, 'win32');
    applyBackgroundAudioSwitches(cli, 'win32');

    expect(cli.switches.get('disable-features')).toBe(
      'FooFeature,BarFeature,CalculateNativeWinOcclusion',
    );
  });

  it('does not add Windows-only occlusion feature flag on macOS or Linux', () => {
    const macCli = createFakeCommandLine();
    applyBackgroundAudioSwitches(macCli, 'darwin');
    expect(macCli.switches.has('disable-features')).toBe(false);

    const linuxCli = createFakeCommandLine();
    applyBackgroundAudioSwitches(linuxCli, 'linux');
    expect(linuxCli.switches.has('disable-features')).toBe(false);
  });

  it('exports a valid self-contained keep-alive recovery snippet', () => {
    expect(AUDIO_KEEPALIVE_RECOVERY_SCRIPT).toContain('audio[data-backspace="keepalive"]');
    expect(AUDIO_KEEPALIVE_RECOVERY_SCRIPT).toContain('el.play()');
  });
});

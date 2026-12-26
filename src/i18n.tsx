import { useSyncExternalStore } from 'react';
import { getCurrentLanguage, setCurrentLanguage, type AppLanguage } from './i18nCore';
import { ClearScreenNative } from './native/ClearScreenNative';

let language: AppLanguage = getCurrentLanguage();
const listeners = new Set<() => void>();

function emit(): void {
  for (const listener of listeners) listener();
}

function subscribe(listener: () => void): () => void {
  listeners.add(listener);
  return () => { listeners.delete(listener); };
}

export function applyLanguage(next: AppLanguage): void {
  const normalized: AppLanguage = next === 'en' ? 'en' : 'zh';
  language = normalized;
  setCurrentLanguage(normalized);
  emit();
}

/** Subscribe a component to language changes (see AppText and the settings screen). */
export function useLanguage(): AppLanguage {
  return useSyncExternalStore(subscribe, () => language, () => language);
}

/** Load the persisted app language once on startup. Missing preference defaults to Chinese. */
export async function initializeLanguage(): Promise<void> {
  try {
    const saved = await ClearScreenNative.getAppLanguage();
    if (saved === 'en' || saved === 'zh') applyLanguage(saved);
  } catch {
    // Keep the Chinese default if the native setting cannot be read.
  }
}

/** Switch language immediately in the UI and persist it for native surfaces. */
export async function changeLanguage(next: AppLanguage): Promise<void> {
  const previous = language;
  applyLanguage(next);
  try {
    await ClearScreenNative.setAppLanguage(next);
  } catch (error) {
    applyLanguage(previous);
    throw error;
  }
}
import React from 'react';
import {
  Text as RNText,
  TextInput as RNTextInput,
  type TextProps,
  type TextInputProps,
} from 'react-native';
import { translateText } from '../i18nCore';
import { useLanguage } from '../i18n';

/**
 * RN Text wrapper that translates Chinese source strings to the active app
 * language. Every screen imports Text from here so switching languages updates
 * visible text without duplicating translation calls at every call site.
 */
export function Text({ children, accessibilityLabel, ...rest }: TextProps) {
  useLanguage();
  return (
    <RNText
      {...rest}
      accessibilityLabel={typeof accessibilityLabel === 'string' ? translateText(accessibilityLabel) : accessibilityLabel}
    >
      {React.Children.map(children, child => {
        if (typeof child === 'string') return translateText(child);
        if (typeof child === 'number') return child;
        return child;
      })}
    </RNText>
  );
}

/** TextInput wrapper that translates placeholder and accessibilityLabel. */
export function TextInput({ placeholder, accessibilityLabel, ...rest }: TextInputProps) {
  useLanguage();
  return (
    <RNTextInput
      {...rest}
      placeholder={typeof placeholder === 'string' ? translateText(placeholder) : placeholder}
      accessibilityLabel={typeof accessibilityLabel === 'string' ? translateText(accessibilityLabel) : accessibilityLabel}
    />
  );
}
/**
 * Optional fields for an AgentContext v1 snapshot. Both choices are public
 * text, never actions. Invalid advice must not suppress the underlying event.
 */
export function adviceFields(locale: string, first: string, second: string) {
  const valid = (text: string) => typeof text === 'string' && text.trim().length > 0 &&
    Array.from(text).length <= 80 && !/[\p{Cc}\p{Cf}\p{Zl}\p{Zp}]/u.test(text);
  if (!/^[a-z]{2,3}(-[A-Za-z0-9]{2,8}){0,2}$/.test(locale) ||
      !valid(first) || !valid(second) || first.trim() === second.trim()) return {};
  return {phubAdviceV1: locale, phubTip1: first, phubTip2: second};
}

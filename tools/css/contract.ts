import { readFileSync } from 'node:fs';
import { parser as cssParser } from '@lezer/css';
import { parser as jsParser } from '@lezer/javascript';
import type { SyntaxNode } from '@lezer/common';

/**
 * One compatibility contract for the two shipped Lynx targets. The data is a
 * trimmed, pinned copy of @lynx-js/css-defines (see contract-data.json).
 * The rules below are deliberately narrower than browser CSS: only syntax the
 * pinned dataset confirms for both stock Android Lynx 3.9.0 and web_lynx is
 * accepted, and an unrecognised value is reported instead of being assumed.
 */
export type CssDiagnostic = {
  path: string;
  line: number;
  column: number;
  endLine: number;
  endColumn: number;
  message: string;
};

type Support = {
  version_added?: string | boolean | null;
  partial_implementation?: boolean;
  notes?: string;
};
type ContractFeature = { support: { android?: Support; web_lynx?: Support }; description?: string };
type ContractProperty = {
  type: string;
  support: { android?: Support; web_lynx?: Support };
  values?: Array<{ value: string; version?: string }>;
  syntax?: string;
  shorthand?: boolean;
  keywords?: string[];
  features?: Record<string, ContractFeature>;
};
type ContractData = {
  dataset: { name: string; version: string; source: string };
  target: { android: string; webLynx: string };
  properties: Record<string, ContractProperty>;
};

const contract = JSON.parse(
  readFileSync(new URL('./contract-data.json', import.meta.url), 'utf8'),
) as ContractData;

export const CSS_CONTRACT_TARGET = `Android Lynx ${contract.target.android} + web_lynx`;

const PROPERTIES = contract.properties;
const MAX_DIAGNOSTICS = 400;

// Runtime partial support is not a compatibility guarantee. `direction` is the
// sole exception: its web note documents `rtl` as equivalent to `lynx-rtl`, and
// the property is part of the documented stock styling surface.
const ALLOW_PARTIAL_ROOT = new Set(['direction']);

const GLOBAL_KEYWORDS = new Set(['inherit', 'initial']);
const LENGTH_UNITS = new Set(['px', '%', 'vw', 'vh', 'rem', 'em', 'rpx']);
const TIME_UNITS = new Set(['s', 'ms']);
const ANGLE_UNITS = new Set(['deg', 'rad', 'turn', 'grad']);
const FR_UNITS = new Set(['fr']);
const LINE_STYLES = new Set(['none', 'hidden', 'dotted', 'dashed', 'solid', 'double', 'groove', 'ridge', 'inset', 'outset']);
const LINE_WIDTHS = new Set(['thin', 'medium', 'thick']);
const POSITION_KEYWORDS = new Set(['left', 'right', 'top', 'bottom', 'center']);
const BACKGROUND_REPEAT = new Set(['repeat', 'repeat-x', 'repeat-y', 'no-repeat', 'space', 'round']);
const BACKGROUND_BOX = new Set(['border-box', 'padding-box', 'content-box']);
const BACKGROUND_KEYWORDS = new Set([
  'none',
  'auto',
  'cover',
  'contain',
  ...POSITION_KEYWORDS,
  ...BACKGROUND_REPEAT,
  ...BACKGROUND_BOX,
  'border-area',
]);
const FLEX_ALIGNMENT = new Set([
  'flex-start', 'flex-end', 'center', 'space-between', 'space-around', 'space-evenly',
  'stretch', 'start', 'end', 'baseline', 'auto',
]);
const TEXT_DECORATION = new Set(['none', 'underline', 'overline', 'line-through', 'solid', 'double', 'dotted', 'dashed', 'wavy']);
const TIMING_KEYWORDS = new Set(['linear', 'ease', 'ease-in', 'ease-out', 'ease-in-out', 'ease-in-ease-out', 'step-start', 'step-end']);
const ANIMATION_DIRECTIONS = new Set(['normal', 'reverse', 'alternate', 'alternate-reverse']);
const ANIMATION_FILL = new Set(['none', 'forwards', 'backwards', 'both']);
const ANIMATION_PLAY = new Set(['paused', 'running']);
const TIMING_FUNCTIONS = new Set(['cubic-bezier', 'steps', 'square-bezier']);
const TRANSFORM_FUNCTIONS = new Set([
  'translate', 'translatex', 'translatey', 'translatez', 'translate3d',
  'rotate', 'rotatex', 'rotatey', 'rotatez',
  'scale', 'scalex', 'scaley',
  'skew', 'skewx', 'skewy',
  'matrix', 'matrix3d',
]);
const FILTER_FUNCTIONS = new Set(['blur', 'grayscale', 'brightness', 'contrast', 'saturate']);
const CLIP_FUNCTIONS = new Set(['circle', 'inset', 'ellipse', 'path', 'polygon']);
const GRADIENT_FUNCTIONS = new Set(['linear-gradient', 'radial-gradient', 'conic-gradient']);
const COLOR_FUNCTIONS = new Set(['rgb', 'rgba', 'hsl', 'hsla']);
const SAFE_AREA_VALUES = new Set([
  'safe-area-inset-top', 'safe-area-inset-right', 'safe-area-inset-bottom', 'safe-area-inset-left',
]);
const GRADIENT_KEYWORDS = new Set([
  'to', 'left', 'right', 'top', 'bottom', 'center',
  'circle', 'ellipse', 'closest-side', 'farthest-side', 'closest-corner', 'farthest-corner',
  'at', 'from', 'in', 'from', 'srgb', 'srgb-linear', 'oklab', 'oklch',
]);
const CLIP_KEYWORDS = new Set([
  'at', 'center', 'left', 'right', 'top', 'bottom',
  'closest-side', 'farthest-side', 'closest-corner', 'farthest-corner',
  'round', 'nonzero', 'evenodd',
]);
const GRID_KEYWORDS = new Set([
  'auto', 'max-content', 'fit-content', 'min-content', 'span',
  'row', 'column', 'dense',
]);

const PROPERTY_KEYWORDS: Record<string, ReadonlySet<string>> = {
  background: BACKGROUND_KEYWORDS,
  'background-image': new Set(['none']),
  'background-position': new Set([...POSITION_KEYWORDS, 'auto']),
  'background-size': new Set(['auto', 'cover', 'contain']),
  'background-repeat': BACKGROUND_REPEAT,
  'background-origin': BACKGROUND_BOX,
  'background-clip': new Set([...BACKGROUND_BOX, 'border-area']),
  border: new Set([...LINE_STYLES, ...LINE_WIDTHS, 'none', 'transparent']),
  'border-top': new Set([...LINE_STYLES, ...LINE_WIDTHS, 'none', 'transparent']),
  'border-right': new Set([...LINE_STYLES, ...LINE_WIDTHS, 'none', 'transparent']),
  'border-bottom': new Set([...LINE_STYLES, ...LINE_WIDTHS, 'none', 'transparent']),
  'border-left': new Set([...LINE_STYLES, ...LINE_WIDTHS, 'none', 'transparent']),
  'border-inline': new Set([...LINE_STYLES, ...LINE_WIDTHS, 'none', 'transparent']),
  'border-block': new Set([...LINE_STYLES, ...LINE_WIDTHS, 'none', 'transparent']),
  'border-inline-start': new Set([...LINE_STYLES, ...LINE_WIDTHS, 'none', 'transparent']),
  'border-inline-end': new Set([...LINE_STYLES, ...LINE_WIDTHS, 'none', 'transparent']),
  'border-block-start': new Set([...LINE_STYLES, ...LINE_WIDTHS, 'none', 'transparent']),
  'border-block-end': new Set([...LINE_STYLES, ...LINE_WIDTHS, 'none', 'transparent']),
  'border-style': LINE_STYLES,
  'border-width': LINE_WIDTHS,
  'border-radius': new Set(),
  'text-decoration': TEXT_DECORATION,
  'text-shadow': new Set(['none']),
  'box-shadow': new Set(['none', 'inset']),
  'line-height': new Set(['normal']),
  'letter-spacing': new Set(['normal']),
  'line-spacing': new Set(['normal']),
  overflow: new Set(['visible', 'hidden', 'scroll']),
  'overflow-x': new Set(['visible', 'hidden', 'scroll']),
  'overflow-y': new Set(['visible', 'hidden', 'scroll']),
  'linear-direction': new Set([
    'row', 'row-reverse', 'column', 'column-reverse',
    'horizontal', 'vertical', 'horizontal-reverse', 'vertical-reverse',
  ]),
  flex: new Set(['none', 'auto']),
  'flex-flow': new Set([
    'row', 'row-reverse', 'column', 'column-reverse',
    'nowrap', 'wrap', 'wrap-reverse',
  ]),
  'justify-content': FLEX_ALIGNMENT,
  'align-items': FLEX_ALIGNMENT,
  'align-self': FLEX_ALIGNMENT,
  'align-content': FLEX_ALIGNMENT,
  'justify-items': FLEX_ALIGNMENT,
  'justify-self': FLEX_ALIGNMENT,
  transform: new Set(['none']),
  'transform-origin': new Set([...POSITION_KEYWORDS, 'auto']),
  filter: new Set(['none']),
  'clip-path': new Set(['none']),
  'offset-path': new Set(['none']),
  'mask-image': new Set(['none']),
  transition: new Set(['none', 'all', ...TIMING_KEYWORDS]),
  animation: new Set([
    'none', 'infinite',
    ...TIMING_KEYWORDS,
    ...ANIMATION_DIRECTIONS,
    ...ANIMATION_FILL,
    ...ANIMATION_PLAY,
  ]),
  'animation-name': new Set(['none']),
  'animation-iteration-count': new Set(['infinite']),
  'animation-direction': ANIMATION_DIRECTIONS,
  'animation-fill-mode': ANIMATION_FILL,
  'animation-play-state': ANIMATION_PLAY,
  'grid-auto-flow': new Set(['row', 'column', 'dense']),
  'grid-column-start': new Set(['auto', 'span']),
  'grid-column-end': new Set(['auto', 'span']),
  'grid-row-start': new Set(['auto', 'span']),
  'grid-row-end': new Set(['auto', 'span']),
  'grid-template-columns': GRID_KEYWORDS,
  'grid-template-rows': GRID_KEYWORDS,
  'grid-auto-columns': GRID_KEYWORDS,
  'grid-auto-rows': GRID_KEYWORDS,
  'aspect-ratio': new Set(['auto']),
  width: new Set(['auto']),
  height: new Set(['auto']),
  top: new Set(['auto']),
  right: new Set(['auto']),
  bottom: new Set(['auto']),
  left: new Set(['auto']),
  'flex-basis': new Set(['auto']),
  margin: new Set(['auto']),
  'margin-top': new Set(['auto']),
  'margin-right': new Set(['auto']),
  'margin-bottom': new Set(['auto']),
  'margin-left': new Set(['auto']),
  'margin-inline-start': new Set(['auto']),
  'margin-inline-end': new Set(['auto']),
  visibility: new Set(['visible', 'hidden', 'none', 'collapse']),
};

const COLOR_CONTEXT = new Set([
  'color', 'background', 'background-color', 'background-image',
  'border', 'border-top', 'border-right', 'border-bottom', 'border-left',
  'border-inline', 'border-block', 'border-inline-start', 'border-inline-end',
  'border-block-start', 'border-block-end',
  'border-color', 'border-top-color', 'border-right-color', 'border-bottom-color',
  'border-left-color', 'border-inline-start-color', 'border-inline-end-color',
  'border-block-start-color', 'border-block-end-color',
  'box-shadow', 'text-shadow', 'text-decoration', 'caret-color',
  'text-stroke', 'text-stroke-color', '-x-placeholder-color', '-x-caret-gradient',
]);

const LENGTH_CONTEXT = new Set([
  'padding', 'padding-top', 'padding-right', 'padding-bottom', 'padding-left',
  'padding-inline-start', 'padding-inline-end',
  'margin', 'margin-top', 'margin-right', 'margin-bottom', 'margin-left',
  'margin-inline-start', 'margin-inline-end',
  'gap', 'row-gap', 'column-gap',
  'border-radius', 'border-top-left-radius', 'border-top-right-radius',
  'border-bottom-left-radius', 'border-bottom-right-radius',
  'border-start-start-radius', 'border-start-end-radius',
  'border-end-start-radius', 'border-end-end-radius',
  'border', 'border-top', 'border-right', 'border-bottom', 'border-left',
  'border-inline', 'border-block', 'border-inline-start', 'border-inline-end',
  'border-block-start', 'border-block-end',
  'background-position', 'background-size', 'flex',
  'transform-origin', 'letter-spacing', 'line-spacing', 'line-height',
  'box-shadow', 'text-shadow', 'clip-path', 'offset-path',
  'aspect-ratio',
]);

const SLASH_PROPERTIES = new Set([
  'aspect-ratio', 'background', 'background-position', 'background-size',
  'border-radius', 'border-top-left-radius', 'border-top-right-radius',
  'border-bottom-left-radius', 'border-bottom-right-radius',
  'border-start-start-radius', 'border-start-end-radius',
  'border-end-start-radius', 'border-end-end-radius',
  'font', 'grid-template',
]);

const UNITLESS_CONTEXT = new Set([
  'line-height', 'flex', 'flex-grow', 'flex-shrink', 'opacity', 'z-index', 'order',
  'aspect-ratio', 'animation-iteration-count', 'animation',
  'grid-column-start', 'grid-column-end', 'grid-row-start', 'grid-row-end',
]);

const CALC_PROPERTIES = new Set([
  'width', 'height', 'min-width', 'max-width', 'min-height', 'max-height',
  'padding', 'padding-top', 'padding-right', 'padding-bottom', 'padding-left',
  'padding-inline-start', 'padding-inline-end',
  'margin', 'margin-top', 'margin-right', 'margin-bottom', 'margin-left',
  'margin-inline-start', 'margin-inline-end',
  'gap', 'row-gap', 'column-gap', 'flex-basis', 'font-size',
  'grid-template-columns', 'grid-template-rows', 'grid-auto-columns', 'grid-auto-rows',
]);

const STRING_PROPERTIES = new Set([
  'font-family', 'grid-template-areas', '-x-caret-gradient',
]);

const URL_PROPERTIES = new Set([
  'background', 'background-image', 'mask-image',
]);

const GRADIENT_PROPERTIES = new Set([
  'color', 'background', 'background-image', 'mask-image', '-x-caret-gradient',
]);

const ALLOWED_PSEUDO_CLASSES = new Set(['active', 'focus', 'hover', 'not', 'root']);
const ALLOWED_PSEUDO_ELEMENTS = new Set(['placeholder', 'selection']);

const ANIMATION_PROPERTY_SOURCES = new Set([
  'transition-property', 'layout-animation-create-property',
  'layout-animation-delete-property', 'layout-animation-update-property',
]);

const NAMED_COLORS = new Set([
  'aliceblue', 'antiquewhite', 'aqua', 'aquamarine', 'azure', 'beige', 'bisque',
  'black', 'blanchedalmond', 'blue', 'blueviolet', 'brown', 'burlywood',
  'cadetblue', 'chartreuse', 'chocolate', 'coral', 'cornflowerblue',
  'cornsilk', 'crimson', 'cyan', 'darkblue', 'darkcyan', 'darkgoldenrod',
  'darkgray', 'darkgreen', 'darkgrey', 'darkkhaki', 'darkmagenta',
  'darkolivegreen', 'darkorange', 'darkorchid', 'darkred', 'darksalmon',
  'darkseagreen', 'darkslateblue', 'darkslategray', 'darkslategrey',
  'darkturquoise', 'darkviolet', 'deeppink', 'deepskyblue', 'dimgray',
  'dimgrey', 'dodgerblue', 'firebrick', 'floralwhite', 'forestgreen',
  'fuchsia', 'gainsboro', 'ghostwhite', 'gold', 'goldenrod', 'gray', 'green',
  'greenyellow', 'grey', 'honeydew', 'hotpink', 'indianred', 'indigo',
  'ivory', 'khaki', 'lavender', 'lavenderblush', 'lawngreen', 'lemonchiffon',
  'lightblue', 'lightcoral', 'lightcyan', 'lightgoldenrodyellow', 'lightgray',
  'lightgreen', 'lightgrey', 'lightpink', 'lightsalmon', 'lightseagreen',
  'lightskyblue', 'lightslategray', 'lightslategrey', 'lightsteelblue',
  'lightyellow', 'lime', 'limegreen', 'linen', 'magenta', 'maroon',
  'mediumaquamarine', 'mediumblue', 'mediumorchid', 'mediumpurple',
  'mediumseagreen', 'mediumslateblue', 'mediumspringgreen', 'mediumturquoise',
  'mediumvioletred', 'midnightblue', 'mintcream', 'mistyrose', 'moccasin',
  'navajowhite', 'navy', 'oldlace', 'olive', 'olivedrab', 'orange',
  'orangered', 'orchid', 'palegoldenrod', 'palegreen', 'paleturquoise',
  'palevioletred', 'papayawhip', 'peachpuff', 'peru', 'pink', 'plum',
  'powderblue', 'purple', 'rebeccapurple', 'red', 'rosybrown', 'royalblue',
  'saddlebrown', 'salmon', 'sandybrown', 'seagreen', 'seashell', 'sienna',
  'silver', 'skyblue', 'slateblue', 'slategray', 'slategrey', 'snow',
  'springgreen', 'steelblue', 'tan', 'teal', 'thistle', 'tomato', 'transparent',
  'turquoise', 'violet', 'wheat', 'white', 'whitesmoke', 'yellow', 'yellowgreen',
]);

function compareVersions(left: string, right: string): number {
  const a = left.split('.').map((part) => Number(part));
  const b = right.split('.').map((part) => Number(part));
  for (let index = 0; index < Math.max(a.length, b.length); index += 1) {
    const av = a[index] ?? 0;
    const bv = b[index] ?? 0;
    if (av !== bv) return av - bv;
  }
  return 0;
}

function numericVersion(value: unknown): string | null {
  return typeof value === 'string' && /^\d+(?:\.\d+){0,2}$/.test(value) ? value : null;
}

function supportAt(support: Support | undefined, backend: 'android' | 'web_lynx', property: string): boolean {
  if (!support) return false;
  if (support.partial_implementation && !ALLOW_PARTIAL_ROOT.has(property)) {
    return false;
  }
  if (support.version_added === true) return true;
  if (support.version_added === false || support.version_added === null || support.version_added === undefined) {
    return false;
  }
  const version = numericVersion(support.version_added);
  if (!version) return false; // Conditional targetSdkVersion gates are not confirmed here.
  if (backend === 'web_lynx') return true; // target is the current web_lynx runtime.
  return compareVersions(version, contract.target.android) <= 0;
}

export function propertyAvailable(property: ContractProperty, name: string): boolean {
  return supportAt(property.support.android, 'android', name) &&
    supportAt(property.support.web_lynx, 'web_lynx', name);
}

function featureAvailable(feature: ContractFeature, property: ContractProperty, name: string): boolean {
  const android = feature.support.android
    ? supportAt(feature.support.android, 'android', name)
    : supportAt(property.support.android, 'android', name);
  const web = feature.support.web_lynx
    ? supportAt(feature.support.web_lynx, 'web_lynx', name)
    : supportAt(property.support.web_lynx, 'web_lynx', name);
  return android && web;
}

function normalizeToken(token: string): string {
  return token.trim().toLowerCase().replace(/\(\)$/, '').replace(/\s+/g, '');
}

type FeatureValueSupport = 'allowed' | 'denied' | 'unknown';

function featureValueStatus(property: ContractProperty, token: string): FeatureValueSupport {
  if (!property.features) return 'unknown';
  const needles = new Set<string>([normalizeToken(token)]);
  let denied = false;
  let allowed = false;
  for (const [key, feature] of Object.entries(property.features)) {
    const names = new Set<string>([normalizeToken(key.replace(/\(\).*$/, ''))]);
    if (feature.description) {
      for (const match of feature.description.matchAll(/<code>([^<]+)<\/code>/g)) {
        names.add(normalizeToken(match[1]));
      }
    }
    let matches = false;
    for (const name of names) {
      if (needles.has(name)) matches = true;
    }
    if (!matches) continue;
    if (featureAvailable(feature, property, key.trim().toLowerCase())) allowed = true;
    else denied = true;
  }
  if (denied) return 'denied';
  return allowed ? 'allowed' : 'unknown';
}

function declaredValueAvailable(property: ContractProperty, value: string): boolean {
  const declared = property.values?.find((item) => item.value.toLowerCase() === value);
  if (!declared) return false;
  const feature = featureValueStatus(property, value);
  if (feature === 'denied') return false;
  if (declared.version) {
    const version = numericVersion(declared.version);
    if (!version || compareVersions(version, contract.target.android) > 0) return false;
  }
  return feature === 'allowed' || feature === 'unknown';
}

class SourceLocator {
  private readonly starts: number[] = [0];

  constructor(private readonly source: string) {
    for (let index = 0; index < source.length; index += 1) {
      if (source.charCodeAt(index) === 10) this.starts.push(index + 1);
    }
  }

  location(offset: number): { line: number; column: number } {
    const target = Math.max(0, Math.min(offset, this.source.length));
    let low = 0;
    let high = this.starts.length - 1;
    while (low < high) {
      const middle = Math.ceil((low + high) / 2);
      if (this.starts[middle] <= target) low = middle;
      else high = middle - 1;
    }
    return { line: low + 1, column: target - this.starts[low] + 1 };
  }
}

type Report = (from: number, to: number, message: string) => void;

function slice(source: string, node: SyntaxNode): string {
  return source.slice(node.from, node.to);
}

function children(node: SyntaxNode): SyntaxNode[] {
  const result: SyntaxNode[] = [];
  for (let child = node.firstChild; child; child = child.nextSibling) result.push(child);
  return result;
}

function firstNamed(node: SyntaxNode, name: string): SyntaxNode | undefined {
  for (let child = node.firstChild; child; child = child.nextSibling) {
    if (child.name === name) return child;
  }
  return undefined;
}

function hasError(node: SyntaxNode): boolean {
  for (let child = node.firstChild; child; child = child.nextSibling) {
    if (child.type.isError || hasError(child)) return true;
  }
  return false;
}

function stringValue(text: string): string {
  if (text.startsWith('"')) {
    try {
      return JSON.parse(text) as string;
    } catch {
      return text.slice(1, -1);
    }
  }
  if (text.startsWith("'")) {
    return text.slice(1, -1)
      .replace(/\\'/g, "'")
      .replace(/\\n/g, '\n')
      .replace(/\\r/g, '\r')
      .replace(/\\t/g, '\t')
      .replace(/\\\\/g, '\\');
  }
  if (text.startsWith('`')) return text.slice(1, -1);
  return text;
}

function isColorContext(property: string, entry: ContractProperty): boolean {
  return entry.type === 'color' || COLOR_CONTEXT.has(property) || property.includes('color');
}

function hasLengthContext(property: string, entry: ContractProperty): boolean {
  return entry.type === 'length' || entry.type === 'border-width' ||
    LENGTH_CONTEXT.has(property) || property.startsWith('grid-') ||
    property.endsWith('-gap');
}

function isTimeContext(property: string, entry: ContractProperty): boolean {
  return entry.type === 'time' || property.includes('duration') ||
    property.includes('delay') || property.startsWith('animation') ||
    property.startsWith('transition') || property.startsWith('layout-animation');
}

function unitLevel(name: string, entry: ContractProperty): boolean {
  if (entry.type === 'number' || entry.type === 'non-negative-number') return true;
  if (UNITLESS_CONTEXT.has(name)) return true;
  if (entry.type === 'complex' && (name === 'transform' || name === 'filter')) return false;
  return false;
}

function unitAllowed(name: string, entry: ContractProperty, unit: string): boolean {
  if (LENGTH_UNITS.has(unit)) {
    return entry.type === 'length' || entry.type === 'border-width' ||
      hasLengthContext(name, entry);
  }
  if (FR_UNITS.has(unit)) return name.startsWith('grid-');
  if (TIME_UNITS.has(unit)) return isTimeContext(name, entry);
  if (ANGLE_UNITS.has(unit)) {
    return name === 'transform' || name.includes('gradient') ||
      name === 'clip-path' || name === 'offset-path' || name === 'rotate';
  }
  return false;
}

type ValueContext = {
  property: string;
  entry: ContractProperty;
  allowUnitless: boolean;
  allowAngles: boolean;
  allowTime: boolean;
  allowStrings: boolean;
  color: boolean;
  gradient: boolean;
  url: boolean;
  calc: boolean;
};

function baseContext(name: string, entry: ContractProperty): ValueContext {
  return {
    property: name,
    entry,
    allowUnitless: unitLevel(name, entry),
    allowAngles: name === 'transform' || name === 'clip-path' || name === 'offset-path',
    allowTime: isTimeContext(name, entry),
    allowStrings: STRING_PROPERTIES.has(name),
    color: isColorContext(name, entry),
    gradient: isColorContext(name, entry) || GRADIENT_PROPERTIES.has(name),
    url: URL_PROPERTIES.has(name),
    calc: CALC_PROPERTIES.has(name),
  };
}

function keywordAllowed(value: string, context: ValueContext): boolean {
  const { property, entry } = context;
  if (GLOBAL_KEYWORDS.has(value)) return true;
  if (value === 'var') return true;
  if (context.color && NAMED_COLORS.has(value)) return true;
  if (entry.type === 'color' && NAMED_COLORS.has(value)) return true;

  if (entry.values?.some((item) => item.value.toLowerCase() === value)) {
    return declaredValueAvailable(entry, value);
  }

  const feature = featureValueStatus(entry, value);
  if (feature === 'denied') return false;
  if (feature === 'allowed') return true;

  if (PROPERTY_KEYWORDS[property]?.has(value)) return true;
  if (property === 'font-family') return true;
  if (property === 'animation-name' || property.endsWith('transition-name')) return true;
  if (property === 'animation') return true;
  if (property === 'transition' || ANIMATION_PROPERTY_SOURCES.has(property)) {
    if (value === 'all' || value === 'none') return true;
    const target = PROPERTIES[value];
    return Boolean(target && propertyAvailable(target, value));
  }
  return false;
}

function checkNumber(node: SyntaxNode, source: string, context: ValueContext, report: Report): void {
  const text = slice(source, node);
  const numeric = Number.parseFloat(text);
  if (!Number.isFinite(numeric)) {
    report(node.from, node.to, `无法识别的数值 "${text}"`);
    return;
  }
  if (context.entry.type === 'non-negative-number' && numeric < 0) {
    report(node.from, node.to, `CSS 属性 ${context.property} 不接受负值`);
  }
  const unitNode = firstNamed(node, 'Unit');
  const unit = unitNode ? slice(source, unitNode).toLowerCase() : '';
  if (unit) {
    if (!unitAllowed(context.property, context.entry, unit)) {
      report(node.from, node.to, `CSS 属性 ${context.property} 不支持单位 "${unit}"（${CSS_CONTRACT_TARGET}）`);
    }
    return;
  }
  const enumNumber = context.entry.type === 'enum' &&
    context.entry.values?.some((item) => item.value === text);
  const zero = numeric === 0;
  if (!enumNumber && context.entry.type === 'enum') {
    report(node.from, node.to, `CSS 属性 ${context.property} 不支持数值 "${text}"（${CSS_CONTRACT_TARGET}）`);
    return;
  }
  if (!enumNumber && !zero && !context.allowUnitless &&
      !(context.entry.type === 'number' || context.entry.type === 'non-negative-number')) {
    report(node.from, node.to, `CSS 属性 ${context.property} 的数值需要受支持的单位（${CSS_CONTRACT_TARGET}）`);
  }
}

function checkString(node: SyntaxNode, context: ValueContext, report: Report): void {
  if (!context.allowStrings && !context.entry.type.match(/string/)) {
    report(node.from, node.to, `CSS 属性 ${context.property} 不接受字符串取值`);
  }
}

function validateCalc(node: SyntaxNode, source: string, report: Report): void {
  const walk = (current: SyntaxNode): void => {
    if (current.type.isError) {
      report(current.from, current.to, 'CSS 语法错误');
      return;
    }
    switch (current.name) {
      case 'NumberLiteral': {
        const unitNode = firstNamed(current, 'Unit');
        const unit = unitNode ? slice(source, unitNode).toLowerCase() : '';
        if (unit && !LENGTH_UNITS.has(unit) && !TIME_UNITS.has(unit)) {
          report(current.from, current.to, `calc() 不支持单位 "${unit}"`);
        }
        return;
      }
      case 'VariableName':
        return;
      case 'CallExpression': {
        const callee = firstNamed(current, 'Callee');
        const name = callee ? slice(source, callee).toLowerCase() : '';
        if (name === 'var') return;
        if (name === 'env') {
          validateEnv(current, source, report);
          return;
        }
        report(current.from, current.to, `calc() 不支持函数 "${name}()"`);
        return;
      }
      case 'BinaryExpression':
      case 'ParenthesizedValue':
      case 'ArgList':
        for (let child = current.firstChild; child; child = child.nextSibling) walk(child);
        return;
      case ',':
      case 'BinOp':
        return;
      default:
        if (current.name === 'ValueName' || current.name === 'ColorLiteral' ||
            current.name === 'StringLiteral' || current.name === 'CallLiteral') {
          report(current.from, current.to, `calc() 不支持 "${slice(source, current)}"`);
          return;
        }
        for (let child = current.firstChild; child; child = child.nextSibling) walk(child);
    }
  };
  const start = node.name === 'CallExpression' ? firstNamed(node, 'ArgList') : node;
  if (start) walk(start);
}

function validateEnv(node: SyntaxNode, source: string, report: Report): void {
  const argList = firstNamed(node, 'ArgList');
  const nameNode = argList ? firstNamed(argList, 'ValueName') : undefined;
  const name = nameNode ? slice(source, nameNode).toLowerCase() : '';
  if (!SAFE_AREA_VALUES.has(name)) {
    report(node.from, node.to, `不支持的 env() 取值 "${name}"（仅支持 safe-area-inset-*）`);
  }
}

function binaryOperator(node: SyntaxNode, source: string): string {
  for (let child = node.firstChild; child; child = child.nextSibling) {
    if (child.name === 'BinOp' || child.name === 'as' || child.name === 'satisfies') {
      return slice(source, child).trim();
    }
  }
  return '';
}

function validateFunctionArgs(
  node: SyntaxNode,
  source: string,
  context: ValueContext,
  mode: string,
  report: Report,
): void {
  const argList = firstNamed(node, 'ArgList') ?? firstNamed(node, 'ParenthesizedContent');
  if (!argList) return;
  const walk = (current: SyntaxNode): void => {
    if (current.type.isError) {
      report(current.from, current.to, 'CSS 语法错误');
      return;
    }
    switch (current.name) {
      case 'NumberLiteral': {
        const text = slice(source, current);
        const unitNode = firstNamed(current, 'Unit');
        const unit = unitNode ? slice(source, unitNode).toLowerCase() : '';
        const numeric = Number.parseFloat(text);
        if (!Number.isFinite(numeric)) {
          report(current.from, current.to, `无法识别的数值 "${text}"`);
          return;
        }
        const gridUnit = mode === 'grid' && FR_UNITS.has(unit);
        if (unit && !gridUnit && !LENGTH_UNITS.has(unit) && !TIME_UNITS.has(unit) && !ANGLE_UNITS.has(unit)) {
          report(current.from, current.to, `不支持的函数参数单位 "${unit}"`);
        }
        if (unit && TIME_UNITS.has(unit) && mode !== 'timing') {
          report(current.from, current.to, `函数 ${mode} 不接受时间单位 "${unit}"`);
        }
        return;
      }
      case 'ValueName': {
        const value = slice(source, current).toLowerCase();
        if (GLOBAL_KEYWORDS.has(value) || value === 'var') return;
        if (mode === 'gradient' && (GRADIENT_KEYWORDS.has(value) || NAMED_COLORS.has(value))) return;
        if (mode === 'clip' && CLIP_KEYWORDS.has(value)) return;
        if (mode === 'grid' && GRID_KEYWORDS.has(value)) return;
        if (mode === 'timing' && new Set([
          'start', 'end', 'jump-start', 'jump-end', 'jump-none', 'jump-both',
        ]).has(value)) return;
        if (mode === 'color' && NAMED_COLORS.has(value)) return;
        report(current.from, current.to, `不支持的函数参数 "${value}"`);
        return;
      }
      case 'ColorLiteral':
        if (mode === 'gradient' || mode === 'color' || mode === 'clip') return;
        report(current.from, current.to, `函数 ${mode} 不接受颜色字面量`);
        return;
      case 'StringLiteral':
        if (mode === 'clip' || mode === 'gradient' || mode === 'url') return;
        report(current.from, current.to, `函数 ${mode} 不接受字符串参数`);
        return;
      case 'CallExpression': {
        const callee = firstNamed(current, 'Callee');
        const name = callee ? slice(source, callee).toLowerCase() : '';
        if (name === 'var') return;
        if (name === 'env') {
          validateEnv(current, source, report);
          return;
        }
        if (mode === 'calc') {
          validateCalc(current, source, report);
          return;
        }
        if (mode === 'grid' && (name === 'minmax' || name === 'repeat' || name === 'fit-content')) {
          validateFunctionArgs(current, source, context, 'grid', report);
          return;
        }
        report(current.from, current.to, `不支持的嵌套函数 "${name}()"`);
        return;
      }
      case 'CallLiteral': {
        const tag = firstNamed(current, 'CallTag');
        const name = tag ? slice(source, tag).toLowerCase() : '';
        if (name === 'url' && mode === 'url') return;
        report(current.from, current.to, `不支持的函数 "${name}()"`);
        return;
      }
      case 'BinaryExpression': {
        const operator = binaryOperator(current, source);
        if (mode === 'calc' || (operator === '/' && (mode === 'color' || mode === 'gradient' || mode === 'clip'))) {
          for (let child = current.firstChild; child; child = child.nextSibling) walk(child);
          return;
        }
        report(current.from, current.to, `函数 ${mode} 不支持算术表达式`);
        return;
      }
      case 'ParenthesizedValue':
      case 'ArgList':
        for (let child = current.firstChild; child; child = child.nextSibling) walk(child);
        return;
      case ',':
      case 'BinOp':
      case 'Important':
        return;
      default:
        for (let child = current.firstChild; child; child = child.nextSibling) walk(child);
    }
  };
  walk(argList);
}

function checkCallExpression(node: SyntaxNode, source: string, context: ValueContext, report: Report): void {
  const callee = firstNamed(node, 'Callee');
  const name = callee ? slice(source, callee).toLowerCase() : '';
  if (name === 'var') return;
  if (name === 'env') {
    validateEnv(node, source, report);
    return;
  }
  if (name === 'calc') {
    if (!context.calc) {
      report(node.from, node.to, `CSS 属性 ${context.property} 不支持 calc()（${CSS_CONTRACT_TARGET}）`);
      return;
    }
    validateCalc(node, source, report);
    return;
  }
  if (name === 'url') {
    if (!context.url) {
      report(node.from, node.to, `CSS 属性 ${context.property} 不支持 url()`);
      return;
    }
    validateFunctionArgs(node, source, context, 'url', report);
    return;
  }
  if ((context.entry.type === 'timing-function' ||
      context.property === 'transition' || context.property === 'animation') &&
      TIMING_FUNCTIONS.has(name)) {
    const timing = context.entry.type === 'timing-function'
      ? context.entry
      : PROPERTIES['transition-timing-function'];
    const feature = timing ? featureValueStatus(timing, name) : 'unknown';
    if (feature === 'denied') {
      report(node.from, node.to, `不支持的动画时间函数 "${name}()"（${CSS_CONTRACT_TARGET}）`);
      return;
    }
    if (name === 'steps') {
      const argList = firstNamed(node, 'ArgList');
      let commas = 0;
      for (let child = argList?.firstChild; child; child = child.nextSibling) {
        if (child.name === ',') commas += 1;
      }
      if (commas < 1) {
        report(node.from, node.to, 'steps() 必须同时提供步数和方向参数，例如 steps(5, end)');
      }
    }
    validateFunctionArgs(node, source, context, 'timing', report);
    return;
  }
  if (context.property === 'transform' && TRANSFORM_FUNCTIONS.has(name)) {
    const feature = featureValueStatus(context.entry, name);
    if (feature !== 'allowed') {
      report(node.from, node.to, `不支持的 transform 函数 "${name}()"（${CSS_CONTRACT_TARGET}）`);
      return;
    }
    const next = { ...context, allowAngles: true, allowUnitless: true };
    validateFunctionArgs(node, source, next, 'transform', report);
    return;
  }
  if (context.property === 'filter' && FILTER_FUNCTIONS.has(name)) {
    const feature = featureValueStatus(context.entry, name);
    if (feature !== 'allowed') {
      report(node.from, node.to, `不支持的 filter 函数 "${name}()"（${CSS_CONTRACT_TARGET}）`);
      return;
    }
    validateFunctionArgs(node, source, { ...context, allowUnitless: true }, 'filter', report);
    return;
  }
  if ((context.property === 'clip-path' || context.property === 'offset-path') && CLIP_FUNCTIONS.has(name)) {
    const feature = featureValueStatus(context.entry, name);
    if (feature !== 'allowed') {
      report(node.from, node.to, `不支持的 ${context.property} 函数 "${name}()"（${CSS_CONTRACT_TARGET}）`);
      return;
    }
    validateFunctionArgs(node, source, context, 'clip', report);
    return;
  }
  if (context.property.startsWith('grid-') && (name === 'repeat' || name === 'minmax' || name === 'fit-content')) {
    validateFunctionArgs(node, source, { ...context, allowUnitless: true }, 'grid', report);
    return;
  }
  if ((context.property === 'width' || context.property === 'height' ||
      context.property === 'min-width' || context.property === 'max-width' ||
      context.property === 'min-height' || context.property === 'max-height') &&
      name === 'fit-content') {
    validateFunctionArgs(node, source, { ...context, allowUnitless: true }, 'grid', report);
    return;
  }
  if (context.color && COLOR_FUNCTIONS.has(name)) {
    validateFunctionArgs(node, source, { ...context, allowUnitless: true }, 'color', report);
    return;
  }
  if (context.gradient && GRADIENT_FUNCTIONS.has(name)) {
    if (name === 'conic-gradient') {
      const feature = featureValueStatus(context.entry, name);
      if (feature !== 'allowed') {
        report(node.from, node.to, `不支持的渐变函数 "${name}()"（${CSS_CONTRACT_TARGET}）`);
        return;
      }
    }
    validateFunctionArgs(node, source, { ...context, allowUnitless: true }, 'gradient', report);
    return;
  }
  report(node.from, node.to, `不支持的 CSS 函数 "${name}()"（${CSS_CONTRACT_TARGET}）`);
}

function checkCallLiteral(node: SyntaxNode, source: string, context: ValueContext, report: Report): void {
  const tag = firstNamed(node, 'CallTag');
  const name = tag ? slice(source, tag).toLowerCase() : '';
  if (name === 'url' && context.url) return;
  if (name === 'url') {
    report(node.from, node.to, `CSS 属性 ${context.property} 不支持 url()`);
    return;
  }
  report(node.from, node.to, `不支持的 CSS 函数 "${name}()"（${CSS_CONTRACT_TARGET}）`);
}

function checkValueNode(node: SyntaxNode, source: string, context: ValueContext, report: Report): void {
  if (node.type.isError) {
    report(node.from, node.to, 'CSS 语法错误');
    return;
  }
  switch (node.name) {
    case 'ValueName': {
      const value = slice(source, node).toLowerCase();
      if (!keywordAllowed(value, context)) {
        report(node.from, node.to, `不支持的 CSS 取值 "${slice(source, node)}"（${context.property} 在 ${CSS_CONTRACT_TARGET} 下未确认共同支持）`);
      }
      return;
    }
    case 'NumberLiteral':
      checkNumber(node, source, context, report);
      return;
    case 'ColorLiteral':
      if (!context.color) {
        report(node.from, node.to, `CSS 属性 ${context.property} 不接受颜色字面量 "${slice(source, node)}"`);
      }
      return;
    case 'StringLiteral':
      checkString(node, context, report);
      return;
    case 'VariableName':
      return;
    case 'CallExpression':
      checkCallExpression(node, source, context, report);
      return;
    case 'CallLiteral':
      checkCallLiteral(node, source, context, report);
      return;
    case 'BinaryExpression': {
      const operator = binaryOperator(node, source);
      if (operator === '/' && SLASH_PROPERTIES.has(context.property)) {
        for (let child = node.firstChild; child; child = child.nextSibling) {
          checkValueNode(child, source, context, report);
        }
        return;
      }
      report(node.from, node.to, `CSS 属性 ${context.property} 不支持未确认的算术表达式（${CSS_CONTRACT_TARGET}）`);
      return;
    }
    case 'ParenthesizedValue':
      report(node.from, node.to, `CSS 属性 ${context.property} 不支持未确认的括号表达式（${CSS_CONTRACT_TARGET}）`);
      return;
    case 'BracketedValue':
      report(node.from, node.to, `CSS 属性 ${context.property} 不支持方括号取值（如命名网格线）`);
      return;
    case 'BracedValue':
      report(node.from, node.to, `CSS 属性 ${context.property} 不支持花括号取值`);
      return;
    case 'Important':
    case ',':
    case '/':
    case ';':
      return;
    default:
      for (let child = node.firstChild; child; child = child.nextSibling) {
        checkValueNode(child, source, context, report);
      }
  }
}

function validateDeclaration(
  node: SyntaxNode,
  source: string,
  report: Report,
): void {
  const parts = children(node);
  const key = parts.find((part) => part.name === 'PropertyName' || part.name === 'VariableName');
  if (!key) {
    report(node.from, node.to, 'CSS 声明缺少属性名');
    return;
  }
  if (key.name === 'VariableName') {
    // Custom properties accept arbitrary values, but malformed values are
    // still rejected by the CSS parser before they reach the runtime.
    if (hasError(node)) report(node.from, node.to, 'CSS 语法错误');
    return;
  }

  const name = slice(source, key).trim().toLowerCase();
  const entry = PROPERTIES[name];
  if (!entry) {
    report(key.from, key.to, `不支持的 CSS 属性 "${name}"（${CSS_CONTRACT_TARGET}）`);
    return;
  }
  if (!propertyAvailable(entry, name)) {
    report(key.from, key.to, `CSS 属性 "${name}" 未被 ${CSS_CONTRACT_TARGET} 共同支持`);
    return;
  }

  const colon = parts.findIndex((part) => part.name === ':');
  const valueNodes = colon >= 0
    ? parts.slice(colon + 1).filter((part) => part.name !== 'Important' && part.name !== ';')
    : [];
  if (valueNodes.length === 0) {
    report(node.from, node.to, `CSS 属性 "${name}" 缺少取值`);
    return;
  }
  const context = baseContext(name, entry);
  for (const value of valueNodes) checkValueNode(value, source, context, report);
}

function validateSelector(node: SyntaxNode, source: string, report: Report): void {
  if (node.name === 'AttributeSelector') {
    report(node.from, node.to, `不支持属性选择器 "${slice(source, node)}"（CSS 样式匹配不支持）`);
    return;
  }
  if (node.name === 'NestingSelector') {
    report(node.from, node.to, '不支持 CSS 嵌套选择器 "&"');
    return;
  }
  if (node.name === 'PseudoClassSelector') {
    const text = slice(source, node);
    const isElement = text.startsWith('::');
    const nameNode = firstNamed(node, 'PseudoClassName');
    const name = nameNode ? slice(source, nameNode).toLowerCase() : '';
    const allowed = isElement ? ALLOWED_PSEUDO_ELEMENTS.has(name) : ALLOWED_PSEUDO_CLASSES.has(name);
    if (!allowed) {
      report(node.from, node.to, `不支持的 CSS ${isElement ? '伪元素' : '伪类'} "${text}"（${CSS_CONTRACT_TARGET}）`);
      return;
    }
  }
  for (let child = node.firstChild; child; child = child.nextSibling) {
    validateSelector(child, source, report);
  }
}

function atRuleLabel(node: SyntaxNode, source: string): string {
  return slice(source, node).match(/^@[-\w]+/)?.[0] ?? '@at-rule';
}

const AT_RULE_REASONS: Record<string, string> = {
  MediaStatement: '@media 在 Android Lynx 中不生效',
  ImportStatement: '@import 只有部分支持，未列入共同兼容基线',
  SupportsStatement: '@supports 不受支持',
  CharsetStatement: '@charset 不受支持',
  NamespaceStatement: '@namespace 不受支持',
  ScopeStatement: '@scope 不受支持',
  FontFeatureStatement: '@font-feature-values 不受支持',
};

function visitCss(node: SyntaxNode, source: string, report: Report): void {
  if (node.type.isError) {
    report(node.from, node.to, 'CSS 语法错误');
    return;
  }
  if (node.name === 'Declaration') {
    validateDeclaration(node, source, report);
    return;
  }
  const reason = AT_RULE_REASONS[node.name];
  if (reason) {
    report(node.from, node.to, `不支持的 CSS at-rule ${atRuleLabel(node, source)}：${reason}`);
    return;
  }
  if (node.name === 'AtRule' || node.name === 'FontFaceStatement') {
    report(node.from, node.to, `不支持的 CSS at-rule ${atRuleLabel(node, source)}（${CSS_CONTRACT_TARGET}）`);
    return;
  }
  if (node.name === 'RuleSet' || node.name === 'KeyframesStatement') {
    if (node.name === 'RuleSet') {
      const selector = node.firstChild;
      if (selector) validateSelector(selector, source, report);
    }
    for (let child = node.firstChild; child; child = child.nextSibling) {
      visitCss(child, source, report);
    }
    return;
  }
  for (let child = node.firstChild; child; child = child.nextSibling) {
    visitCss(child, source, report);
  }
}

export function validateCss(path: string, source: string): CssDiagnostic[] {
  const locator = new SourceLocator(source);
  const seen = new Set<string>();
  const diagnostics: CssDiagnostic[] = [];
  const report: Report = (from, to, message) => {
    if (diagnostics.length >= MAX_DIAGNOSTICS) return;
    const start = locator.location(from);
    const end = locator.location(Math.max(from, to));
    const key = `${path}\0${start.line}\0${start.column}\0${message}`;
    if (seen.has(key)) return;
    seen.add(key);
    diagnostics.push({
      path,
      line: start.line,
      column: start.column,
      endLine: end.line,
      endColumn: end.column,
      message,
    });
  };

  const tree = cssParser.parse(source);
  visitCss(tree.topNode, source, report);
  return sortDiagnostics(diagnostics);
}

// ---------------------------------------------------------------------------
// Statically resolvable TSX/JSX style declarations.

type Primitive = string | number;
type StyleEntry = { value: Primitive; keyNode: SyntaxNode; valueNode: SyntaxNode };
type StyleMap = Map<string, StyleEntry>;
type MemberValue = { keyNode: SyntaxNode; valueNode: SyntaxNode };

const jsTsx = jsParser.configure({ dialect: 'jsx ts' });
const jsTs = jsParser.configure({ dialect: 'ts' });
const jsJsx = jsParser.configure({ dialect: 'jsx' });

function parseJavaScript(path: string, source: string) {
  const provider = /\.(tsx|jsx)$/i.test(path) ? jsTsx : /\.tsx?$/i.test(path) ? jsTs : jsJsx;
  return provider.parse(source);
}

function rawString(node: SyntaxNode, source: string): string {
  return stringValue(slice(source, node));
}

function propertyKey(node: SyntaxNode, source: string): string | null {
  const first = node.firstChild;
  if (!first) return null;
  if (first.name === 'PropertyDefinition' || first.name === 'PropertyName') {
    const text = slice(source, first);
    return /^[A-Za-z_$][\w$-]*$/.test(text) ? text : null;
  }
  if (first.name === 'String') return rawString(first, source);
  return null;
}

function propertyValue(node: SyntaxNode): SyntaxNode | null {
  let colon = false;
  for (let child = node.firstChild; child; child = child.nextSibling) {
    if (child.name === ':') {
      colon = true;
      continue;
    }
    if (colon) return child;
  }
  return null;
}

type Binding = { initializers: SyntaxNode[] };

function collectBindings(root: SyntaxNode, source: string): Map<string, Binding> {
  const bindings = new Map<string, Binding>();
  const visit = (node: SyntaxNode): void => {
    if (node.name === 'VariableDeclaration' && node.firstChild?.name === 'const') {
      const parts = children(node);
      for (let index = 0; index < parts.length; index += 1) {
        const part = parts[index];
        if (part.name !== 'VariableDefinition') continue;
        const name = slice(source, part);
        if (!/^[A-Za-z_$][\w$]*$/.test(name)) continue;
        let cursor = index + 1;
        while (cursor < parts.length && parts[cursor].name !== 'Equals' && parts[cursor].name !== ',') {
          cursor += 1;
        }
        if (parts[cursor]?.name !== 'Equals') continue;
        const initializer = parts[cursor + 1];
        if (!initializer) continue;
        const binding = bindings.get(name) ?? { initializers: [] };
        if (binding.initializers.length < 4) binding.initializers.push(initializer);
        bindings.set(name, binding);
      }
    }
    for (let child = node.firstChild; child; child = child.nextSibling) visit(child);
  };
  visit(root);
  return bindings;
}

function unwrap(node: SyntaxNode): SyntaxNode {
  let current = node;
  while (current.name === 'ParenthesizedExpression' || current.name === 'TypeAssertion' ||
    current.name === 'AsExpression' || current.name === 'SatisfiesExpression') {
    const inner = current.firstChild?.nextSibling ?? current.firstChild;
    if (!inner) break;
    current = inner;
  }
  return current;
}

function unwrapExpression(node: SyntaxNode, source: string): SyntaxNode {
  let current = unwrap(node);
  while (current.name === 'BinaryExpression') {
    const operator = binaryOperator(current, source);
    if ((operator !== 'as' && operator !== 'satisfies') || !current.firstChild) break;
    current = unwrap(current.firstChild);
  }
  return current;
}

function resolvePrimitive(
  node: SyntaxNode,
  source: string,
  bindings: Map<string, Binding>,
  seen: Set<SyntaxNode>,
): Primitive[] | null {
  const current = unwrap(node);
  switch (current.name) {
    case 'String':
      return [rawString(current, source)];
    case 'Number': {
      const value = Number(slice(source, current));
      return Number.isFinite(value) ? [value] : null;
    }
    case 'TemplateString': {
      const text = slice(source, current);
      if (text.includes('${')) return null;
      return [text.slice(1, -1)];
    }
    case 'UnaryExpression': {
      const parts = children(current);
      const sign = parts.find((part) => part.name === '-' || part.name === '+');
      const numeric = parts.find((part) => part.name === 'Number');
      if (!sign || !numeric) return null;
      const value = Number(slice(source, numeric));
      return Number.isFinite(value) ? [sign.name === '-' ? -value : value] : null;
    }
    case 'BooleanLiteral':
    case 'null':
      return null;
    case 'VariableName': {
      const name = slice(source, current);
      if (name === 'undefined' || name === 'NaN') return null;
      const binding = bindings.get(name);
      if (!binding || seen.has(current)) return null;
      const nextSeen = new Set(seen).add(current);
      const values: Primitive[] = [];
      for (const initializer of binding.initializers) {
        const resolved = resolvePrimitive(initializer, source, bindings, nextSeen);
        if (!resolved) continue;
        values.push(...resolved);
      }
      return values.length > 0 ? values : null;
    }
    case 'MemberExpression': {
      const members = memberValues(current, source, bindings, seen);
      if (!members) return null;
      const values: Primitive[] = [];
      for (const member of members) {
        const resolved = resolvePrimitive(member.valueNode, source, bindings, seen);
        if (resolved) values.push(...resolved);
      }
      return values.length > 0 ? values : null;
    }
    case 'ConditionalExpression': {
      const parts = children(current);
      const question = parts.findIndex((part) => slice(source, part) === '?');
      const colon = parts.findIndex((part) => slice(source, part) === ':');
      if (question < 0 || colon < 0) return null;
      const left = parts[question + 1];
      const right = parts[colon + 1];
      if (!left || !right) return null;
      const values: Primitive[] = [];
      for (const branch of [left, right]) {
        const resolved = resolvePrimitive(branch, source, bindings, seen);
        if (!resolved) return null;
        values.push(...resolved);
      }
      return values.length > 0 ? values : null;
    }
    case 'BinaryExpression': {
      const operator = binaryOperator(current, source);
      if (operator !== 'as' && operator !== 'satisfies') return null;
      return current.firstChild
        ? resolvePrimitive(current.firstChild, source, bindings, seen)
        : null;
    }
    default:
      return null;
  }
}

function memberName(node: SyntaxNode, source: string): string | null {
  let afterDot = false;
  let afterBracket = false;
  for (let child = node.firstChild; child; child = child.nextSibling) {
    if (child.name === '.') {
      afterDot = true;
      continue;
    }
    if (child.name === '[') {
      afterBracket = true;
      continue;
    }
    if (child.name === ']') {
      afterBracket = false;
      continue;
    }
    if (afterDot) return slice(source, child);
    if (afterBracket && (child.name === 'String' || child.name === 'Number')) {
      return child.name === 'String' ? rawString(child, source) : slice(source, child);
    }
  }
  return null;
}

function objectPropertyValues(
  object: SyntaxNode,
  property: string,
  source: string,
): MemberValue[] {
  const values: MemberValue[] = [];
  for (const child of children(object)) {
    if (child.name !== 'Property') continue;
    if (propertyKey(child, source) !== property) continue;
    const valueNode = propertyValue(child);
    const keyNode = child.firstChild;
    if (valueNode && keyNode) values.push({ keyNode, valueNode });
  }
  return values;
}

function memberValues(
  node: SyntaxNode,
  source: string,
  bindings: Map<string, Binding>,
  seen: Set<SyntaxNode>,
): MemberValue[] | null {
  const base = node.firstChild;
  const property = memberName(node, source);
  if (!base || !property || seen.has(node)) return null;
  const nextSeen = new Set(seen).add(node);
  const values: MemberValue[] = [];

  if (base.name === 'VariableName') {
    const binding = bindings.get(slice(source, base));
    if (!binding) return null;
    for (const initializer of binding.initializers) {
      const object = unwrapExpression(initializer, source);
      if (object.name !== 'ObjectExpression') continue;
      values.push(...objectPropertyValues(object, property, source));
    }
    return values.length > 0 ? values : null;
  }

  if (base.name === 'MemberExpression') {
    const parents = memberValues(base, source, bindings, nextSeen);
    if (!parents) return null;
    for (const parent of parents) {
      const object = unwrapExpression(parent.valueNode, source);
      if (object.name !== 'ObjectExpression') continue;
      values.push(...objectPropertyValues(object, property, source));
    }
    return values.length > 0 ? values : null;
  }

  return null;
}

function resolveObjects(
  node: SyntaxNode,
  source: string,
  bindings: Map<string, Binding>,
  seen: Set<SyntaxNode>,
): StyleMap[] | null {
  const current = unwrap(node);
  switch (current.name) {
    case 'null':
    case 'false':
      return [];
    case 'ObjectExpression': {
      const maps = resolveObjectVariants(current, source, bindings, seen);
      return maps;
    }
    case 'ArrayExpression': {
      const maps: StyleMap[] = [];
      for (let child = current.firstChild; child; child = child.nextSibling) {
        if (child.name === '[' || child.name === ']' || child.name === ',') continue;
        const resolved = resolveObjects(child, source, bindings, seen);
        if (!resolved) return null;
        maps.push(...resolved);
      }
      return maps.length > 0 ? maps : [];
    }
    case 'ConditionalExpression': {
      const parts = children(current);
      const question = parts.findIndex((part) => slice(source, part) === '?');
      const colon = parts.findIndex((part) => slice(source, part) === ':');
      if (question < 0 || colon < 0) return null;
      const maps: StyleMap[] = [];
      for (const branch of [parts[question + 1], parts[colon + 1]]) {
        if (!branch) return null;
        const resolved = resolveObjects(branch, source, bindings, seen);
        if (!resolved) return null;
        maps.push(...resolved);
      }
      return maps;
    }
    case 'VariableName': {
      const name = slice(source, current);
      if (name === 'undefined' || name === 'null') return [];
      const binding = bindings.get(name);
      if (!binding || seen.has(current)) return null;
      const nextSeen = new Set(seen).add(current);
      const maps: StyleMap[] = [];
      for (const initializer of binding.initializers) {
        const resolved = resolveObjects(initializer, source, bindings, nextSeen);
        if (!resolved) return null;
        maps.push(...resolved);
      }
      return maps;
    }
    case 'MemberExpression': {
      const members = memberValues(current, source, bindings, seen);
      if (!members) return null;
      const maps: StyleMap[] = [];
      for (const member of members) {
        const resolved = resolveObjects(member.valueNode, source, bindings, seen);
        if (!resolved) return null;
        maps.push(...resolved);
      }
      return maps;
    }
    case 'BinaryExpression': {
      const operator = binaryOperator(current, source);
      if (operator !== 'as' && operator !== 'satisfies') return null;
      return current.firstChild ? resolveObjects(current.firstChild, source, bindings, seen) : null;
    }
    default:
      return null;
  }
}

function resolveObjectVariants(
  node: SyntaxNode,
  source: string,
  bindings: Map<string, Binding>,
  seen: Set<SyntaxNode>,
): StyleMap[] | null {
  const maps: StyleMap[] = [new Map()];
  for (let child = node.firstChild; child; child = child.nextSibling) {
    if (child.name !== 'Property') continue;
    const first = child.firstChild;
    if (!first) continue;
    if (first.name === 'Spread') {
      const spreadNode = first.nextSibling;
      if (!spreadNode) continue;
      const spreadMaps = resolveObjects(spreadNode, source, bindings, seen);
      if (!spreadMaps) return null;
      if (maps.length * spreadMaps.length > 32) return null;
      const next: StyleMap[] = [];
      for (const base of maps) {
        for (const spread of spreadMaps) {
          const merged = new Map(base);
          for (const [key, value] of spread) merged.set(key, value);
          next.push(merged);
        }
      }
      maps.splice(0, maps.length, ...next);
      continue;
    }
    const key = propertyKey(child, source);
    if (!key) return null;
    const keyNode = first;
    const valueNode = propertyValue(child);
    let values: Primitive[] | null = null;
    if (valueNode) {
      values = resolvePrimitive(valueNode, source, bindings, seen);
    } else {
      const binding = bindings.get(key);
      if (binding) {
        values = [];
        for (const initializer of binding.initializers) {
          const resolved = resolvePrimitive(initializer, source, bindings, seen);
          if (resolved) values.push(...resolved);
        }
        if (values.length === 0) values = null;
      }
    }
    if (!values) return null;
    if (maps.length * values.length > 32) return null;
    const next: StyleMap[] = [];
    for (const base of maps) {
      for (const value of values) {
        const copy = new Map(base);
        copy.set(key, { value, keyNode, valueNode: valueNode ?? keyNode });
        next.push(copy);
      }
    }
    maps.splice(0, maps.length, ...next);
  }
  return maps;
}

function kebabStyleName(key: string): string {
  if (key.startsWith('--')) return key;
  const kebab = key.replace(/[A-Z]/g, (letter) => `-${letter.toLowerCase()}`);
  return /^[a-z-]/.test(kebab) ? kebab : `-${kebab}`;
}

function numberStyleValue(name: string, entry: ContractProperty | undefined, value: number): string {
  if (!entry) return String(value);
  if (UNITLESS_CONTEXT.has(name)) return String(value);
  if (entry.type === 'length' || entry.type === 'border-width' ||
      (entry.type === 'complex' && hasLengthContext(name, entry))) {
    return value === 0 ? '0' : `${value}px`;
  }
  if (entry.type === 'time') return `${value}ms`;
  return String(value);
}

function validateStyleText(
  name: string,
  valueText: string,
  location: { from: number; to: number },
  report: Report,
): void {
  const synthetic = `x{${name}:${valueText}}`;
  const tree = cssParser.parse(synthetic);
  const declaration = findDeclaration(tree.topNode);
  if (!declaration) {
    report(location.from, location.to, `无法解析 CSS 属性 "${name}" 的取值`);
    return;
  }
  const entry = PROPERTIES[name];
  if (!entry) return;
  const parts = children(declaration);
  const colon = parts.findIndex((part) => part.name === ':');
  const values = colon >= 0
    ? parts.slice(colon + 1).filter((part) => part.name !== 'Important' && part.name !== ';')
    : [];
  if (values.length === 0) {
    report(location.from, location.to, `CSS 属性 "${name}" 缺少取值`);
    return;
  }
  const context = baseContext(name, entry);
  for (const value of values) {
    checkValueNode(value, synthetic, context, (_from, _to, message) => {
      report(location.from, location.to, message);
    });
  }
}

function findDeclaration(node: SyntaxNode): SyntaxNode | null {
  if (node.name === 'Declaration') return node;
  for (let child = node.firstChild; child; child = child.nextSibling) {
    const found = findDeclaration(child);
    if (found) return found;
  }
  return null;
}

function validateInlineStyle(text: string, from: number, report: Report): void {
  const css = `x{${text}}`;
  visitCss(cssParser.parse(css).topNode, css, (start, end, message) => {
    report(from + Math.min(text.length, Math.max(0, start - 2)),
      from + Math.min(text.length, Math.max(0, end - 2)), message);
  });
}

function validateStyleAttribute(
  attribute: SyntaxNode,
  source: string,
  bindings: Map<string, Binding>,
  report: Report,
): void {
  let escape: SyntaxNode | null = null;
  for (let child = attribute.firstChild; child; child = child.nextSibling) {
    if (child.name === 'JSXEscape') escape = child;
    if (child.name === 'JSXAttributeValue') {
      validateInlineStyle(slice(source, child).slice(1, -1), child.from + 1, report);
      return;
    }
  }
  if (!escape) return;
  const expression = children(escape).find((part) => part.name !== '{' && part.name !== '}');
  if (!expression) return;
  const maps = resolveObjects(expression, source, bindings, new Set());
  if (!maps) {
    const strings = resolvePrimitive(expression, source, bindings, new Set());
    if (strings?.length && strings.every((value) => typeof value === 'string')) {
      for (const text of strings) {
        const css = `x{${text}}`;
        visitCss(cssParser.parse(css).topNode, css, (_from, _to, message) =>
          report(expression.from, expression.to, message));
      }
      return;
    }
    report(expression.from, expression.to, '无法确认动态样式兼容性。请使用 CSS 类或可解析的字面量。');
    return;
  }
  for (const style of maps) {
    for (const [key, item] of style) {
      if (key.startsWith('--')) continue;
      const name = kebabStyleName(key);
      const entry = PROPERTIES[name];
      const valueText = typeof item.value === 'number'
        ? numberStyleValue(name, entry, item.value)
        : item.value;
      const location = { from: item.keyNode.from, to: item.valueNode.to };
      if (!entry) {
        report(location.from, location.to, `不支持的 CSS 属性 "${name}"（${CSS_CONTRACT_TARGET}）`);
        continue;
      }
      if (!propertyAvailable(entry, name)) {
        report(location.from, location.to, `CSS 属性 "${name}" 未被 ${CSS_CONTRACT_TARGET} 共同支持`);
        continue;
      }
      validateStyleText(name, valueText, location, report);
    }
  }
}

export function validateJsxStyles(path: string, source: string): CssDiagnostic[] {
  const locator = new SourceLocator(source);
  const diagnostics: CssDiagnostic[] = [];
  const seen = new Set<string>();
  const report: Report = (from, to, message) => {
    if (diagnostics.length >= MAX_DIAGNOSTICS) return;
    const start = locator.location(from);
    const end = locator.location(Math.max(from, to));
    const key = `${path}\0${start.line}\0${start.column}\0${message}`;
    if (seen.has(key)) return;
    seen.add(key);
    diagnostics.push({
      path,
      line: start.line,
      column: start.column,
      endLine: end.line,
      endColumn: end.column,
      message,
    });
  };

  const tree = parseJavaScript(path, source);
  const bindings = collectBindings(tree.topNode, source);
  const visit = (node: SyntaxNode): void => {
    if (node.name === 'JSXAttribute') {
      const nameNode = node.firstChild;
      if (nameNode && slice(source, nameNode) === 'style') {
        validateStyleAttribute(node, source, bindings, report);
      }
      return;
    }
    for (let child = node.firstChild; child; child = child.nextSibling) visit(child);
  };
  visit(tree.topNode);
  return sortDiagnostics(diagnostics);
}

function sortDiagnostics(diagnostics: CssDiagnostic[]): CssDiagnostic[] {
  return diagnostics.sort((left, right) =>
    left.path.localeCompare(right.path) || left.line - right.line || left.column - right.column);
}

export function validateSource(path: string, source: string): CssDiagnostic[] {
  if (/\.[cm]?css$/i.test(path)) return validateCss(path, source);
  if (/\.(tsx|jsx|ts|js|mts|cts|mjs|cjs)$/i.test(path)) return validateJsxStyles(path, source);
  return [];
}

export function formatDiagnostics(diagnostics: readonly CssDiagnostic[], limit = 40): string {
  const lines = diagnostics.slice(0, limit).map((item) =>
    `${item.path}:${item.line}:${item.column} ${item.message}`);
  if (diagnostics.length > limit) lines.push(`… 另有 ${diagnostics.length - limit} 处问题`);
  return lines.join('\n');
}

export const CSS_CONTRACT_DATASET = `${contract.dataset.name}@${contract.dataset.version}`;

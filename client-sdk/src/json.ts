import { EasyBpmError } from './errors.js';
/** Copy before async credential resolution; reject silent JSON data loss and accessors. */
export function jsonCopy(value: unknown): unknown {
  try { return copy(value); } catch { throw new EasyBpmError('configuration'); }
}
function copy(value: unknown, ancestors = new Set<object>(), depth = 0): unknown {
  if (depth > 128) throw new EasyBpmError('configuration');
  if (value === null || typeof value === 'string' || typeof value === 'boolean') return value;
  if (typeof value === 'number' && Number.isFinite(value) && !Object.is(value, -0)) return value;
  if (typeof value !== 'object' || ancestors.has(value)) throw new EasyBpmError('configuration');
  const proto = Object.getPrototypeOf(value);
  if (!Array.isArray(value) && proto !== Object.prototype && proto !== null) throw new EasyBpmError('configuration');
  ancestors.add(value);
  try {
    if (Object.getOwnPropertySymbols(value).length) throw new EasyBpmError('configuration');
    const result: unknown[] | Record<string, unknown> = Array.isArray(value) ? [] : Object.create(null);
    const keys = Object.keys(value);
    const ownNames = Object.getOwnPropertyNames(value);
    if (ownNames.length !== keys.length + (Array.isArray(value) ? 1 : 0)) throw new EasyBpmError('configuration');
    if (Array.isArray(value) && (keys.length !== value.length || keys.some((k, i) => k !== String(i)))) throw new EasyBpmError('configuration');
    for (const key of keys) {
      const property = Object.getOwnPropertyDescriptor(value, key);
      if (!property || !('value' in property)) throw new EasyBpmError('configuration');
      (result as Record<string, unknown>)[key] = copy(property.value, ancestors, depth + 1);
    }
    return result;
  } finally { ancestors.delete(value); }
}

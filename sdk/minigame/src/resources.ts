// Match the build manifest's restricted segments. Never resolve against an H5 <base>.
export function packageURL(base: string, path: string): string {
  const relative = typeof path === 'string' ? path.replace(/^\.\//, '') : '';
  if (!relative.split('/').every((part) => /^[A-Za-z0-9_@-][A-Za-z0-9_@.-]{0,199}$/.test(part))) {
    throw Error('Invalid MiniGame package path');
  }
  return new URL(relative, base).href;
}

type FileResult = { data: string | ArrayBuffer; errMsg: string };
type FileError = { errMsg: string };
export interface ReadFileOptions {
  filePath: string;
  encoding?: 'utf8';
  success?(result: FileResult): void;
  fail?(error: FileError): void;
  complete?(result: FileResult | FileError): void;
}

export function resources(base: string, signal: AbortSignal) {
  async function read(options: ReadFileOptions): Promise<FileResult> {
    const { filePath, encoding } = options;
    if (encoding !== undefined && encoding !== 'utf8') throw Error('Unsupported encoding');
    const response = await fetch(packageURL(base, filePath), {
      credentials: 'omit',
      redirect: 'error',
      signal,
    });
    if (!response.ok) throw Error('Cannot read package file');
    const data = encoding ? await response.text() : await response.arrayBuffer();
    return { data, errMsg: 'readFile:ok' };
  }
  const files = {
    readFile(options: ReadFileOptions) {
      // Separate fulfillment and rejection so a thrown user callback cannot cause a second completion.
      void read(options).then(
        (result) => {
          if (signal.aborted) return;
          try {
            options.success?.(result);
          } finally {
            options.complete?.(result);
          }
        },
        (error) => {
          if (signal.aborted) return;
          const result = { errMsg: 'readFile:fail ' + error.message };
          try {
            options.fail?.(result);
          } finally {
            options.complete?.(result);
          }
        },
      );
    },
  };
  return {
    getFileSystemManager: () => files,
    createImage(): HTMLImageElement {
      const image = new Image();
      image.crossOrigin = 'anonymous';
      // Keep a real CanvasImageSource, including decode(), onload and onerror.
      const src = Object.getOwnPropertyDescriptor(HTMLImageElement.prototype, 'src')!;
      Object.defineProperty(image, 'src', {
        get: () => src.get!.call(image),
        set(path: string) {
          if (signal.aborted) return;
          try {
            src.set!.call(image, packageURL(base, path));
          } catch {
            queueMicrotask(() => {
              if (!signal.aborted) image.dispatchEvent(new Event('error'));
            });
          }
        },
      });
      return image;
    },
  };
}

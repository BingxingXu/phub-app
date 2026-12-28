import { existsSync, lstatSync, mkdirSync, readFileSync, writeFileSync } from 'node:fs';
import { dirname, join } from 'node:path';

export function copier(root:string, check:boolean) {
  const changes: string[] = [];
  const path = (relative: string) => {
    let current = root;
    for (const part of relative.split('/')) {
      if (!part || part === '..' || part === '.') throw Error('Invalid SDK path: ' + relative);
      current = join(current, part);
      if (lstatSync(current, { throwIfNoEntry: false })?.isSymbolicLink()) {
        throw Error('Refusing SDK symlink: ' + relative);
      }
    }
    return current;
  };
  function copy(from: string, to: string, transform?: (text: string) => string) {
    const contents = readFileSync(path(from));
    const expected = transform ? Buffer.from(transform(contents.toString())) : contents;
    const destination = path(to);
    if (existsSync(destination) && expected.equals(readFileSync(destination))) return;
    changes.push(to);
    if (!check) {
      mkdirSync(dirname(destination), { recursive: true });
      writeFileSync(destination, expected);
    }
  }
  function files(from: string, to: string, names: string[]) {
    for (const name of names) copy(from + '/' + name, to + '/' + name);
  }

  return {changes, path, copy, files};
}

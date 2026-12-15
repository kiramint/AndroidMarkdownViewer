import { cp, mkdir, readFile, readdir, writeFile } from 'node:fs/promises';
import { resolve } from 'node:path';
import { build } from 'esbuild';

const output = resolve(process.argv[2] ?? 'app/build/generated/readerAssets');
await mkdir(output, { recursive: true });
await build({
  entryPoints: ['reader/reader.js'],
  bundle: true,
  minify: true,
  legalComments: 'inline',
  target: ['chrome80'],
  outfile: resolve(output, 'reader.js'),
});
for (const name of ['reader.html', 'reader.css']) {
  await cp(resolve('reader', name), resolve(output, name));
}
await cp('node_modules/katex/dist/katex.min.css', resolve(output, 'katex.min.css'));
await cp('node_modules/katex/dist/fonts', resolve(output, 'fonts'), {
  recursive: true,
  filter: path => !/\.(?:ttf|woff)$/.test(path),
});

const { packages } = JSON.parse(await readFile('package-lock.json', 'utf8'));
const notices = [];
for (const [path, info] of Object.entries(packages)) {
  if (!path || info.dev || info.optional) continue;
  for (const file of (await readdir(path)).sort()) {
    if (!/^(licen[sc]e|copying|notice)(\.|$)/i.test(file)) continue;
    const license = await readFile(resolve(path, file), 'utf8');
    notices.push(path.split('node_modules/').at(-1) + ' ' + info.version + ' · ' + file + '\n\n' + license.trim());
  }
}
await writeFile(resolve(output, 'third-party-notices.txt'), notices.join('\n\n'));

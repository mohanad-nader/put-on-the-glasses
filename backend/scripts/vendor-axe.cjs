#!/usr/bin/env node
// Copies axe-core into the backend so that /api/eval/axe.js can serve it to the page under test.
//
//   cd backend
//   npm install --no-save --prefix .axe axe-core
//   node scripts/vendor-axe.cjs .axe/node_modules/axe-core
//
// With no argument it looks for an installed "axe-core" package from the current folder.
// axe-core is MPL-2.0 licensed: keep it as the unchanged file it ships as.
const fs = require('fs');
const path = require('path');

const given = process.argv[2];
let dir;
try {
  dir = given ? path.resolve(given) : path.dirname(require.resolve('axe-core/package.json', { paths: [process.cwd()] }));
} catch {
  console.error('axe-core was not found. Install it first: npm install --no-save --prefix .axe axe-core');
  process.exit(1);
}

const source = path.join(dir, 'axe.min.js');
if (!fs.existsSync(source)) {
  console.error('No axe.min.js in ' + dir);
  process.exit(1);
}
const version = JSON.parse(fs.readFileSync(path.join(dir, 'package.json'), 'utf8')).version;
const target = path.resolve(__dirname, '..', 'src', 'main', 'resources', 'eval', 'axe.min.js');
fs.mkdirSync(path.dirname(target), { recursive: true });
fs.copyFileSync(source, target);
console.log('axe-core ' + version + ' copied to ' + path.relative(process.cwd(), target));

// Builds app/src/main/assets/adblock-resources.json from a uBlock Origin checkout:
// uBO's scriptlets (for `##+js(...)` rules) and redirect stubs (for `$redirect=` rules),
// in the Resource format adblock-rust's Engine::use_resources() reads.
//
// uBO's source is only *parsed* (with acorn), never run.
//
//   git clone --depth 1 https://github.com/gorhill/uBlock.git /tmp/uBlock
//   npm i acorn            (anywhere; point ACORN at it if it isn't resolvable from here)
//   ACORN=/path/to/node_modules/acorn/dist/acorn.mjs node tools/gen-resources.mjs /tmp/uBlock
import fs from 'fs';
import path from 'path';
import { pathToFileURL } from 'url';

const ubo = process.argv[2];
if (!ubo) { console.error('usage: node tools/gen-resources.mjs <uBlock checkout>'); process.exit(1); }
const acorn = await import(process.env.ACORN ? pathToFileURL(process.env.ACORN) : 'acorn');
const out = path.join(import.meta.dirname, '..', 'app', 'src', 'main', 'assets', 'adblock-resources.json');
const TRUSTED = 1; // PermissionMask bit given to uBO's own lists (see lib.rs)

const resDir = path.join(ubo, 'src/js/resources');
const fns = new Map();      // function name -> source
const regs = [];            // { fnIdent, details-node }

function walk(node, visit) {
  if (!node || typeof node.type !== 'string') return;
  visit(node);
  for (const k in node) {
    const v = node[k];
    if (Array.isArray(v)) v.forEach(c => walk(c, visit));
    else if (v && typeof v.type === 'string') walk(v, visit);
  }
}

const aliases = new Map(); // `export const X = __Y__` where __Y__ is imported as Y
// Helpers some scriptlets import from outside resources/ (ArglistParser, JSONPath, urlSkip).
const files = [...fs.readdirSync(resDir).filter(f => f.endsWith('.js')).map(f => path.join(resDir, f)),
  ...['arglist-parser.js', 'jsonpath.js', 'urlskip.js'].map(f => path.join(ubo, 'src/js', f))];
for (const file of files) {
  const src = fs.readFileSync(file, 'utf8');
  const ast = acorn.parse(src, { ecmaVersion: 'latest', sourceType: 'module' });
  const imported = new Map();
  for (let st of ast.body) {
    if (st.type === 'ImportDeclaration') for (const sp of st.specifiers) if (sp.imported) imported.set(sp.local.name, sp.imported.name);
    if (st.type === 'ExportNamedDeclaration' && st.declaration) st = st.declaration;
    if (st.type === 'FunctionDeclaration' || st.type === 'ClassDeclaration') fns.set(st.id.name, src.slice(st.start, st.end));
    if (st.type === 'VariableDeclaration') for (const d of st.declarations)
      if (d.init?.type === 'Identifier' && imported.has(d.init.name)) aliases.set(d.id.name, imported.get(d.init.name));
  }
  walk(ast, n => {
    if (n.type !== 'CallExpression') return;
    const c = n.callee;
    if (c.type === 'Identifier' && c.name === 'registerScriptlet' && n.arguments.length === 2)
      regs.push({ fnIdent: n.arguments[0].name, obj: n.arguments[1] });
    else if (c.type === 'MemberExpression' && c.object.name === 'builtinScriptlets' && c.property.name === 'push')
      regs.push({ fnIdent: null, obj: n.arguments[0] });
  });
}

/** Static value of an object-literal node: strings, booleans, arrays, identifiers (as {ident}). */
function value(n) {
  switch (n.type) {
    case 'Literal': return n.value;
    case 'ArrayExpression': return n.elements.map(value);
    case 'Identifier': return { ident: n.name };
    case 'ObjectExpression': {
      const o = {};
      for (const p of n.properties) o[p.key.name ?? p.key.value] = value(p.value);
      return o;
    }
    default: throw new Error('unsupported node ' + n.type);
  }
}

const list = regs.map(r => {
  const d = value(r.obj);
  const fnIdent = r.fnIdent ?? d.fn?.ident;
  return { ...d, fnIdent };
});
const nameOfFn = new Map(list.map(d => [d.fnIdent, d.name]));

const b64 = s => Buffer.from(s).toString('base64');
const resources = [];
const seen = new Set();
let missing = 0;
for (const d of list) {
  if (seen.has(d.name)) continue;
  const src = fns.get(d.fnIdent) ?? fns.get(aliases.get(d.fnIdent));
  if (!src) { missing++; console.warn('no source for', d.name); continue; }
  seen.add(d.name);
  const deps = (d.dependencies || []).map(x => typeof x === 'string' ? x : nameOfFn.get(x.ident)).filter(Boolean);
  resources.push({
    name: d.name,
    aliases: (d.aliases || []).filter(a => typeof a === 'string'),
    kind: { mime: d.name.endsWith('.fn') ? 'fn/javascript' : 'application/javascript' },
    content: b64(src),
    dependencies: deps,
    ...(d.requiresTrust ? { permission: TRUSTED } : {}),
  });
}

// Redirect stubs (noop.js, 1x1.gif, googletagmanager_gtm.js, ...): redirect-resources.js is
// `export default new Map([ [ 'name', { alias, data, params } ], ... ])`.
const rsrc = fs.readFileSync(path.join(ubo, 'src/js/redirect-resources.js'), 'utf8');
const rast = acorn.parse(rsrc, { ecmaVersion: 'latest', sourceType: 'module' });
const mapNode = rast.body.find(s => s.type === 'ExportDefaultDeclaration').declaration.arguments[0];
const MIME = { js: 'application/javascript', gif: 'image/gif', png: 'image/png', html: 'text/html', css: 'text/css',
  json: 'application/json', txt: 'text/plain', mp3: 'audio/mp3', mp4: 'video/mp4', xml: 'text/xml' };
const war = path.join(ubo, 'src/web_accessible_resources');
let skipped = 0;
for (const pair of mapNode.elements) {
  const [name, details] = value(pair);
  const mime = MIME[name.split('.').pop()] || (name === 'empty' ? 'text/plain' : null);
  const file = path.join(war, name);
  if (!mime || !fs.existsSync(file) || seen.has(name)) { skipped++; continue; }
  seen.add(name);
  const alias = details.alias;
  resources.push({
    name,
    aliases: alias ? (Array.isArray(alias) ? alias : [alias]) : [],
    kind: { mime },
    content: fs.readFileSync(file).toString('base64'),
  });
}

fs.writeFileSync(out, JSON.stringify(resources));
console.log(`${resources.length} resources (${missing} scriptlets without source, ${skipped} redirects skipped)`);
console.log(`→ ${out} (${fs.statSync(out).size} bytes)`);

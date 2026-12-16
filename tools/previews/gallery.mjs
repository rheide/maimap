// Run on the three hosted exports before publishing. The second argument is
// the overworld places.json. Only the Tidewick category inside its crop is public.
import {readFileSync, writeFileSync} from 'node:fs';
import {join} from 'node:path';

const [root, source] = process.argv.slice(2);
if (!source) throw Error('Usage: node gallery.mjs STATIC_DIRECTORY OVERWORLD_PLACES_JSON');
const maps = {vanilla:'Vanilla village', city:'Glassworks district', tidewick:'Tidewick'};
const places = JSON.parse(readFileSync(source, 'utf8'));
const inline = value => JSON.stringify(value).replaceAll('<', '\\u003c');
const pages = [];
for (const id of Object.keys(maps)) {
    const path = join(root, id, 'index.html');
    const html = readFileSync(path, 'utf8');
    const data = JSON.parse(html.split('<script id="data" type="application/json">')[1].split('</script>')[0]);
    if (!data.staticDemo || data.scenes.length !== 1) throw Error('Expected a static preview in '+path);
    const scene = data.scenes[0];
    const pins = id !== 'tidewick' ? [] : places.filter(p =>
        p.category === 'Tidewick' && p.x >= scene.x && p.x < scene.x + scene.size &&
        p.z >= scene.z && p.z < scene.z + scene.size
    ).map(({name, category, x, y, z}) => {
        if (typeof name !== 'string' || !name.trim() || name.length > 80 || /[\x00-\x1f\x7f]/.test(name) ||
            ![x,y,z].every(Number.isInteger) || Math.abs(y) > 32768) throw Error('Invalid gallery pin');
        return {name, category, x, y, z};
    });
    if (id === 'tidewick' && !pins.length) throw Error('No Tidewick pins found');
    // Keep gallery navigation out of standalone exports and live dimension menus.
    const hook = 'init().catch(fail);';
    const clean = html.replace(/\/\* gallery:start \*\/[\s\S]*?\/\* gallery:end \*\/\n/, '');
    if (clean.split(hook).length !== 2) throw Error('Viewer startup changed in '+path);
    const setup = `/* gallery:start */
{
    const menu = el('dimension'), current = ${inline(id)};
    menu.setAttribute('aria-label','Map preview');
    for (const [key, name] of Object.entries(${inline(maps)}))
        menu.add(new Option(name, key, key === current, key === current));
    menu.hidden = false;
    el('dimension-name').hidden = true;
    menu.onchange = () => location.assign('../' + menu.value + '/');
    addEventListener('pageshow', () => menu.value = current);
    serverMarks = ${inline(pins)}.map(validatePin);
}
/* gallery:end */
`;
    pages.push([path, clean.replace(hook, () => setup + hook)]);
    console.log(id, pins.length, 'published pins');
}
for (const [path, html] of pages) writeFileSync(path, html);

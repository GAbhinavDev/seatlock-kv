// Exercise the replay logic without requiring a browser or network.
const fs = require('node:fs');
const assert = require('node:assert/strict');
const path = require('node:path');
const dir = path.resolve(__dirname,'../docs');
class Element {
  constructor() {
    this.style = {setProperty: (k,v) => { this.style[k]=v; }};
    this.attributes = {};
    this.children = [];
    this.classList = {toggle: (k, v) => {this[k] = v;}};
  }
  appendChild(el) { this.children.push(el); return el; }
  replaceChildren(...els) { this.children = els; }
  insertCell() { return this.appendChild(new Element()); }
  insertRow() { return this.appendChild(new Element()); }
  setAttribute(key,value) { this.attributes[key]=value; }
  removeAttribute(key) { delete this.attributes[key]; }
}
const markup = fs.readFileSync(path.join(dir,'index.html'),'utf8');
const nodes = Object.fromEntries([...markup.matchAll(/id="(.*?)"/g)].map(m=>[m[1],new Element()]));
const choices = [...markup.match(/<div class="choices">(.*?)<\/div>/)[1].matchAll(/<button.*?>(\d+)<\/button>/g)]
  .map(m=>Object.assign(new Element(),{textContent:m[1]}));
const other = {'.steps':new Element(), 'details':new Element()};
global.window = {};
global.document = {
  querySelectorAll: sel => sel==='.choices button'?choices:[],
  querySelector: sel => other[sel],
  getElementById: id => nodes[id],
  createElement: () => new Element()
};
require(path.join(dir,'runs.js'));
require(path.join(dir,'app.js'));
assert.equal(choices.length,3);
assert.equal(nodes.count.textContent,'100 clients.');
for (const choice of choices) {
  choice.onclick();
  const count = Number(choice.textContent);
  assert.equal(nodes.dots.children.length,count);
  assert.equal(nodes.dots.children.filter(c=>c.className==='won').length,1);
  assert.equal(nodes.results.children.length,count);
  assert.equal(nodes.first.textContent,nodes.holder.textContent);
  nodes.next.onclick(); assert.equal(nodes.lease.textContent,'1 ms left');
  nodes.next.onclick(); assert.equal(nodes.holder.textContent,'new');
  nodes.next.onclick(); assert.match(nodes.reply.textContent,/:0/);
  assert.equal(nodes.holder.textContent,'new');
  nodes.next.onclick(); assert.equal(nodes.holder.textContent,'Available');
  nodes.back.onclick(); assert.equal(nodes.holder.textContent,'new');
  other['.steps'].children[1].onclick(); assert.equal(nodes.lease.textContent,'1 ms left');
  nodes.reset.onclick(); assert.equal(nodes.back.disabled,true);
  console.log('PASS  controls, replies and ownership transitions for',count,'clients');
}

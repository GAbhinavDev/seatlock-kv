'use strict';
const byId = id => document.getElementById(id);
const choices = [...document.querySelectorAll('.choices button')];
let selected = window.races.at(-1);
let index = 0;
const titles = ['Race', 'Retry', 'Restart', 'Late cancellation', 'Release'];
const steps = titles.map((title, i) => {
  const b = document.createElement('button');
  b.textContent = '0' + (i + 1);
  b.setAttribute('aria-label', 'Step ' + (i+1) + ', ' + title);
  b.onclick = () => show(i);
  document.querySelector('.steps').appendChild(b);
  return b;
});

function show(next) {
  index = next;
  const {count, winner} = selected;
  const scenes = [
    ['One request wins', 'Each client asks for the same empty key. NX lets the server create the lease exactly once. The other clients receive a null reply.',
      'SET seat:42 ' + winner + ' NX PX 30000', '+OK', winner, 30000, 0],
    ['One millisecond left', 'A new student tries to claim the seat just before expiry. The first lease still holds, so the server rejects the request.',
      'SET seat:42 new NX PX 30000', '$-1   ·   no change', winner, 1, 29999],
    ['A new student takes over', 'The server restarts at the expiry boundary. It uses the original deadline from disk and removes the old lease. A new request now succeeds.',
      'SET seat:42 new NX PX 30000', '+OK', 'new', 30000, 30000],
    ['A late cancellation arrives', 'The first student tries to cancel. A plain DEL would remove the new booking. RELEASE checks the token and leaves the new holder in place.',
      'RELEASE seat:42 ' + winner, ':0   ·   owner unchanged', 'new', 30000, 30000],
    ['The right student releases it', 'The current holder supplies the matching token. A final GET confirms the key is gone. Try another run to compare client replies.',
      'RELEASE seat:42 new', ':1   ·   seat available', 'Available', 0, 30000]
  ];
  const [title, body, cmd, reply, holder, left, t] = scenes[index];
  for (const [id, value] of Object.entries({
    title, body, holder, step: 'Checkpoint 0'+(index+1)+' / 05',
    request: '→ '+cmd, reply: '← '+reply, clock:'t + '+(t/1000).toFixed(3)+' s',
    lease:left ? left.toLocaleString('en-US')+' ms left' : 'No active lease',
    next:['Retry early →','Restart →','Cancel late →','Release seat →','Replay ↺'][index]
  })) byId(id).textContent = value;
  byId('fill').style.width = 100 * left / 30000 + '%';
  byId('back').disabled = index === 0;
  steps.forEach((b, i) => {
    b.classList.toggle('past',i<index);
    if (i===index) b.setAttribute('aria-current','step');
    else b.removeAttribute('aria-current');
  });
}

function loadRun(run) {
  selected = run;
  const {count, winner, attempts} = run;
  byId('count').textContent = count + ' clients.';
  byId('first').textContent = winner;
  byId('no').replaceChildren(document.createElement('i'), (count-1)+' declined');
  choices.forEach(b => b.setAttribute('aria-pressed', Number(b.textContent)===count));
  const dots = byId('dots'), results = byId('results');
  dots.style.setProperty('--cols', Math.ceil(Math.sqrt(count)));
  dots.replaceChildren();
  results.replaceChildren();
  for (const [client, reply, micros] of attempts) {
    const el = document.createElement('div');
    el.title = 'c'+client+' • '+reply;
    if (reply === '+OK') { el.className = 'won'; el.textContent = '✓'; }
    dots.appendChild(el);
    const row = results.insertRow();
    for (const item of ['c'+client, reply, micros+' µs']) row.insertCell().textContent = item;
  }
  document.querySelector('details').open = false;
  show(0);
}
choices.forEach((b,i) => b.onclick = () => loadRun(window.races[i]));
byId('reset').onclick = () => loadRun(selected);
byId('back').onclick = () => show(Math.max(0,index - 1));
byId('next').onclick = () => show((index + 1) % steps.length);
loadRun(selected);

// The comparison is populated from the assertions in FencingRecoveryChecks.
for (const [branch, ms, request, reply] of (window.lateCancellation || [])) {
  const body = document.getElementById("late-" + branch);
  if (!body) continue;
  const row = body.insertRow();
  for (const value of [ms, request, reply]) row.insertCell().textContent = String(value);
}

// Rows are the asserted observations emitted by FencingChecks.
for (const values of (window.fenceTrace || [])) {
  const row = document.getElementById('fence-trace').insertRow();
  for (const value of values) row.insertCell().textContent = String(value);
}

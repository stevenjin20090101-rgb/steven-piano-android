/* ============================================================================
   Steven Piano - Android player for the self-playing acoustic piano
   Copyright (c) 2026 Steven Jin <stevenjin20090101@gmail.com>
   Original author & creator: Steven Jin.
   Licensed under the MIT License (see LICENSE). This copyright and attribution
   notice MUST be preserved in all copies or substantial portions of the work.
   Authorship provenance (Ed25519 fingerprint): eab16a502f679465  - see PROVENANCE.md
   ============================================================================ */

// The panel's People page (M90): an ES module the frame (app.js) imports the first time the section `people` shows,
// create(host, body, tools) → { show(), hide(), render(state) }, as quiet.js is. Five views: Live (the camera with its
// boxes, white for someone unknown and the name over a person named), People (everyone the camera has learned, with
// their pictures: name, Greet, merge, not the same, delete; Delete everyone), Visitors (visits a day and the latest
// sightings), Played by (pieces and who played them) and Recordings (a day's minutes, each played in a <video>).
//
// On the tablet's own address the live view is MJPEG (up to ten frames a second); through the relay (host.RELAYED) it is
// a still every 2.5 s, only while this page is visible, and both stop after five minutes until Keep watching: the relay's
// requests count against the Cloudflare account's free daily allowance. A recorded minute plays from its address on the
// tablet's own address (byte ranges); through the relay, which passes no ranges, it is fetched whole and played from
// memory. Every element is built with DOM calls, what the tablet says goes in as text, sizes go through the CSSOM, and
// every request is built from host.ROOT. Nothing here moves on its own: no spinners, no looping motion.

const VIEWS = [
  ['live', 'Live'],
  ['people', 'People'],
  ['visitors', 'Visitors'],
  ['played', 'Played by'],
  ['recordings', 'Recordings'],
];
const STORED_VIEW = 'steven-piano-people-view';

/** The live view's pace and limits (the brief's: a still every 2-3 s through the relay, five minutes until Keep watching). */
const STILL_EVERY_MS = 2500;
const WATCH_MS = 5 * 60 * 1000;
const NAME_MAX = 40;
const VISITOR_DAYS = 14;

const WORDS = {
  off: 'The camera is off. Turn it on in Settings › Camera, or on the tablet: Piano › System.',
  notOffered: "This tablet's app has no camera.",
  starting: 'The camera is starting…',
  models: 'Fetching the face models…',
  liveNote: 'A white box is someone the camera doesn\'t know by name; a named person has their name over the box.',
  relayNote: 'Over the internet the live view shows a still every few seconds.',
  watched: 'The live view paused after five minutes.',
  keepWatching: 'Keep watching',
  watching: 'Someone else is watching the live view. Try again in a moment.',
  stopped: 'The live view stopped.',
  tryAgain: 'Try again',
  noPeople: 'No one yet. The camera learns everyone it sees as Unknown #1, #2 and so on; name them here.',
  greet: 'Greet',
  greetNote: 'Greet: the tablet says hi to them by name when Greeting is on in Settings › Camera.',
  same: 'Same person',
  notSame: 'Not the same',
  deleteEveryone: 'Delete everyone',
  deleteEveryoneTitle: 'Delete everyone?',
  deleteEveryoneMessage: 'Every person the camera knows, their pictures, sightings and who played what are deleted from this tablet. This can\'t be undone. Recordings stay until they age out.',
  noVisitors: 'No one seen in the last two weeks.',
  noPlays: 'No pieces played while the camera was on.',
  noRecordings: 'No recordings. The camera keeps the minutes with movement or a face, and a minute either side.',
  busy: "The camera's process didn't answer. Try again.",
};

export function create(host, body, tools) {
  const { h, fill } = host;
  linkStyles(h);

  let showing = false;
  let view = storedView();
  let status = null;
  let statusRead = false;
  let notOffered = false;

  // ---- The page: the views' switch, a status line, the view ----------------------------------------------------------

  const capsule = h('p', { class: 'capsule glass people-capsule', role: 'status', 'aria-live': 'polite', hidden: true });
  if (tools) fill(tools, capsule);
  const switcher = h('div', { class: 'segmented people-switch', role: 'group', 'aria-label': 'Show' });
  const statusLine = h('p', { class: 'note people-status', hidden: true });
  const holder = h('div', { class: 'people-view' });
  fill(body, h('div', { class: 'people-page stack' }, switcher, statusLine, holder));

  function renderSwitch() {
    host.segmented(switcher, VIEWS, view, (key) => {
      if (key === view) return;
      leaveView();
      view = key;
      rememberView(key);
      renderSwitch();
      enterView();
    });
  }

  async function readStatus() {
    try {
      status = await host.get(host.ROOT + '/api/faces');
      notOffered = false;
    } catch (e) {
      status = null;
      notOffered = e && e.status === 404;
      if (!notOffered) host.failed(e);
    }
    statusRead = true;
    renderStatus();
    return status;
  }

  function cameraOn() {
    return !!(status && status.camera && status.state === 'on');
  }

  function renderStatus() {
    let line = '';
    let pill = '';
    if (notOffered) line = WORDS.notOffered;
    else if (status && !status.camera) {
      line = WORDS.off;
      pill = 'Camera off';
    } else if (status) {
      if (status.state === 'models') line = status.progress >= 0 ? `${WORDS.models} ${status.progress}%` : WORDS.models;
      else if (status.state !== 'on' && status.problem) line = status.problem;
      else if (status.state !== 'on') line = WORDS.starting;
      pill = status.state === 'on' ? (status.recording ? 'Camera on · recording' : 'Camera on') : 'Camera starting';
    }
    statusLine.textContent = line;
    statusLine.hidden = !line;
    capsule.textContent = pill;
    capsule.hidden = !pill;
  }

  // ---- Live ---------------------------------------------------------------------------------------------------------

  const live = {
    started: 0,
    timer: 0,
    seq: 0,
    image: null,
    paused: false,
    failed: '',
  };

  function buildLive() {
    const image = h('img', { class: 'people-live-image', alt: 'The camera, live, with boxes over the faces it sees' });
    live.image = image;
    const frame = h('div', { class: 'card people-live' }, image);
    const after = h('div', { class: 'people-live-after' });
    const notes = [h('p', { class: 'note inset', text: WORDS.liveNote })];
    if (host.RELAYED) notes.push(h('p', { class: 'note inset', text: WORDS.relayNote }));
    fill(holder, frame, after, ...notes);
    live.after = after;
    startWatching();
  }

  /** The live view, again for five minutes. */
  function startWatching() {
    stopWatching();
    live.started = Date.now();
    live.paused = false;
    live.failed = '';
    renderLiveAfter();
    if (!cameraOn()) {
      if (live.image) live.image.removeAttribute('src');
      return;
    }
    if (host.RELAYED) nextStill();
    else {
      live.image.onerror = () => {
        if (!live.image.getAttribute('src')) return;
        live.failed = WORDS.stopped;
        live.image.removeAttribute('src');
        renderLiveAfter();
      };
      live.image.src = host.ROOT + `/api/faces/live.mjpg?t=${Date.now()}`;
      live.timer = setTimeout(pauseWatching, WATCH_MS);
    }
  }

  /** The stream closed (the image loses its address) and the stills' timer stopped. */
  function stopWatching() {
    clearTimeout(live.timer);
    live.timer = 0;
    if (live.image) {
      live.image.onerror = null;
      if (!host.RELAYED) live.image.removeAttribute('src');
    }
  }

  function pauseWatching() {
    stopWatching();
    live.paused = true;
    renderLiveAfter();
  }

  /** One still through the relay, then the next 2.5 s after it came, while the page shows and is visible. */
  async function nextStill() {
    live.timer = 0;
    if (!showing || view !== 'live' || live.paused) return;
    if (Date.now() - live.started > WATCH_MS) {
      pauseWatching();
      return;
    }
    if (document.visibilityState !== 'visible') {
      live.timer = setTimeout(nextStill, STILL_EVERY_MS);
      return;
    }
    try {
      const still = await host.get(host.ROOT + '/api/faces/still');
      if (still && typeof still.image === 'string' && still.image.startsWith('data:image/jpeg;base64,') && live.image) {
        live.image.src = still.image;
        live.seq = still.seq;
      }
    } catch (e) {
      if (e && e.status === 409) {
        await readStatus();
        live.failed = WORDS.stopped;
        renderLiveAfter();
        return;
      }
      if (e && e.status !== 503) host.failed(e);
    }
    if (showing && view === 'live' && !live.paused) live.timer = setTimeout(nextStill, STILL_EVERY_MS);
  }

  function renderLiveAfter() {
    if (!live.after) return;
    const parts = [];
    if (live.paused || live.failed) {
      const again = h('button', { class: 'outlined', type: 'button', text: live.paused ? WORDS.keepWatching : WORDS.tryAgain });
      again.addEventListener('click', async () => {
        await readStatus();
        startWatching();
      });
      parts.push(h('div', { class: 'people-live-line' }, h('span', { class: 'note', text: live.paused ? WORDS.watched : live.failed }), again));
    }
    fill(live.after, ...parts);
  }

  // A tab put away stops the stills at once; shown again, they go on.
  document.addEventListener('visibilitychange', () => {
    if (!showing || view !== 'live' || !host.RELAYED || live.paused) return;
    if (document.visibilityState === 'visible' && !live.timer) nextStill();
  });

  // ---- People -------------------------------------------------------------------------------------------------------

  let people = null;

  async function loadPeople() {
    fill(holder, h('p', { class: 'note inset', text: 'Reading…' }));
    try {
      people = await host.get(host.ROOT + '/api/faces/people');
      renderPeople();
    } catch (e) {
      people = null;
      fill(holder, h('p', { class: 'empty', text: e && e.status === 404 ? WORDS.notOffered : (e && e.message) || WORDS.busy }));
      if (e && e.status !== 404 && e.status !== 503) host.failed(e);
    }
  }

  const byId = () => new Map((people && Array.isArray(people.people) ? people.people : []).map((p) => [p.id, p]));

  function face(person, size) {
    const box = h('div', { class: `people-face ${size || ''}` });
    const first = person && Array.isArray(person.faces) ? person.faces[0] : null;
    if (first) box.append(h('img', { src: host.ROOT + `/api/art/faces/face/${first}`, alt: '', loading: 'lazy', decoding: 'async' }));
    else box.append(host.glyph('g-person'));
    return box;
  }

  function renderPeople() {
    if (view !== 'people') return;
    const list = people && Array.isArray(people.people) ? people.people : [];
    const known = byId();
    const parts = [];
    const asks = (people && Array.isArray(people.suggestions) ? people.suggestions : []).filter((s) => known.has(s.a) && known.has(s.b)).slice(0, 3);
    if (asks.length) parts.push(h('section', { class: 'card people-asks', 'aria-label': 'Look-alikes' }, h('div', { class: 'card-head' }, h('h2', { text: 'Is this the same person?' })), asks.map((s) => ask(known.get(s.a), known.get(s.b)))));
    if (!list.length) parts.push(h('p', { class: 'empty', text: WORDS.noPeople }));
    else {
      parts.push(h('div', { class: 'people-grid' }, list.map((p) => personCard(p, list))));
      if (people.total > list.length) parts.push(h('p', { class: 'note inset', text: `The ${list.length} seen most lately of ${people.total}.` }));
      parts.push(h('p', { class: 'note inset', text: WORDS.greetNote }));
    }
    const everyone = h('button', { class: 'outlined', type: 'button', text: WORDS.deleteEveryone, disabled: !list.length });
    everyone.addEventListener('click', deleteEveryone);
    parts.push(h('div', { class: 'actions' }, everyone));
    fill(holder, ...parts);
  }

  /** "Is this X?": the two side by side, Same person (merged into the named one, else the first learned) or Not the same. */
  function ask(a, b) {
    const same = h('button', { class: 'outlined filled', type: 'button', text: WORDS.same });
    const not = h('button', { class: 'outlined', type: 'button', text: WORDS.notSame });
    const [from, into] = b.name && !a.name ? [a, b] : a.name && !b.name ? [b, a] : a.id < b.id ? [b, a] : [a, b];
    same.addEventListener('click', () => change(host.ROOT + `/api/faces/people/${from.id}/merge`, 'POST', { into: into.id }, `${from.label} is ${into.label} now.`));
    not.addEventListener('click', () => change(host.ROOT + `/api/faces/people/${a.id}/not-same`, 'POST', { other: b.id }, 'Kept apart.'));
    return h('div', { class: 'people-ask' },
      h('div', { class: 'people-pair' }, face(a, 'small'), face(b, 'small')),
      h('p', { class: 'people-ask-line', text: `${a.label} and ${b.label}` }),
      h('div', { class: 'people-ask-actions' }, same, not));
  }

  function personCard(person, everyone) {
    const title = h('p', { class: 'people-name', text: person.label });
    const seen = h('p', { class: 'meta', text: person.lastSeen ? `Seen ${when(person.lastSeen)}` : '' });
    const greet = host.chip(WORDS.greet, !!person.greet, () => change(host.ROOT + `/api/faces/people/${person.id}`, 'PUT', { greet: !person.greet }), !person.name);
    if (!person.name) greet.title = 'Name them first';
    const rename = h('button', { class: 'text-button', type: 'button', text: person.name ? 'Rename' : 'Name' });
    const more = h('select', { class: 'people-more', 'aria-label': `More for ${person.label}` },
      h('option', { value: '', text: 'More…' }),
      h('option', { value: 'delete', text: 'Delete' }),
      ...everyone.filter((o) => o.id !== person.id).slice(0, 200).map((o) => h('option', { value: `merge:${o.id}`, text: `Same person as ${o.label}` })));
    const card = h('article', { class: 'card people-card', 'aria-label': person.label }, face(person), h('div', { class: 'people-words' }, title, seen), h('div', { class: 'people-actions' }, greet, rename, more));
    rename.addEventListener('click', () => editName(card, person));
    more.addEventListener('change', () => {
      const choice = more.value;
      more.value = '';
      if (choice === 'delete') deleteOne(person);
      else if (choice.startsWith('merge:')) {
        const into = Number(choice.slice(6));
        const other = everyone.find((o) => o.id === into);
        if (other) mergeInto(person, other);
      }
    });
    return card;
  }

  function editName(card, person) {
    const field = h('input', { class: 'field people-field', type: 'text', maxlength: NAME_MAX, autocomplete: 'off', 'aria-label': `Name for ${person.label}`, placeholder: 'Their name' });
    field.value = person.name || '';
    const save = h('button', { class: 'outlined filled', type: 'submit', text: 'Save' });
    const cancel = h('button', { class: 'text-button', type: 'button', text: 'Cancel' });
    const form = h('form', { class: 'people-name-form', novalidate: true }, field, save, cancel);
    cancel.addEventListener('click', renderPeople);
    form.addEventListener('submit', (event) => {
      event.preventDefault();
      const name = field.value.trim();
      if (name.length > NAME_MAX) {
        host.toast(`A name can be ${NAME_MAX} characters at most.`);
        return;
      }
      change(host.ROOT + `/api/faces/people/${person.id}`, 'PUT', { name: name || null });
    });
    const words = card.querySelector('.people-words');
    if (words) words.replaceWith(form);
    field.focus();
  }

  function mergeInto(person, other) {
    host.confirm({
      title: `${person.label} is ${other.label}?`,
      message: `${person.label}'s pictures, sightings and plays join ${other.label}'s.`,
      action: 'Join them',
      run: () => change(host.ROOT + `/api/faces/people/${person.id}/merge`, 'POST', { into: other.id }),
    });
  }

  function deleteOne(person) {
    host.confirm({
      title: `Delete ${person.label}?`,
      message: 'Their pictures, sightings, snapshots and who played what are deleted from this tablet. If the camera sees them again, it learns them again as someone new.',
      action: 'Delete',
      run: () => change(host.ROOT + `/api/faces/people/${person.id}/delete`, 'POST', {}),
    });
  }

  function deleteEveryone() {
    host.confirm({
      title: WORDS.deleteEveryoneTitle,
      message: WORDS.deleteEveryoneMessage,
      action: WORDS.deleteEveryone,
      run: () => change(host.ROOT + '/api/faces/delete-everyone', 'POST', {}, 'Everyone deleted.'),
    });
  }

  /** A change to the people ([path] from host.ROOT), then the list read again. */
  async function change(path, method, payload, said) {
    try {
      if (method === 'PUT') await host.put(path, payload);
      else await host.post(path, payload);
      if (said) host.toast(said);
    } catch (e) {
      host.failed(e);
    }
    if (view === 'people') await loadPeople();
  }

  // ---- Visitors -----------------------------------------------------------------------------------------------------

  async function loadVisitors() {
    fill(holder, h('p', { class: 'note inset', text: 'Reading…' }));
    try {
      const data = await host.get(host.ROOT + `/api/faces/visitors?days=${VISITOR_DAYS}`);
      if (view === 'visitors') renderVisitors(data);
    } catch (e) {
      fill(holder, h('p', { class: 'empty', text: (e && e.message) || WORDS.busy }));
    }
  }

  function renderVisitors(data) {
    const days = Array.isArray(data && data.days) ? data.days.slice().sort((a, b) => (a.date < b.date ? 1 : -1)) : [];
    const recent = Array.isArray(data && data.recent) ? data.recent : [];
    if (!days.length && !recent.length) {
      fill(holder, h('p', { class: 'empty', text: WORDS.noVisitors }));
      return;
    }
    const most = Math.max(1, ...days.map((d) => d.visits || 0));
    const dayRows = days.map((d) => {
      const bar = h('span', { class: 'people-bar' });
      bar.style.width = `${Math.round(((d.visits || 0) / most) * 100)}%`;
      return h('li', { class: 'row' },
        h('span', { class: 'people-day', text: dayName(d.date) }),
        h('span', { class: 'people-bar-track' }, bar),
        h('span', { class: 'meta', text: `${d.visits} ${d.visits === 1 ? 'visit' : 'visits'} · ${d.people} ${d.people === 1 ? 'person' : 'people'}` }));
    });
    const sightingRows = recent.map((s) => h('li', { class: 'row' },
      s.snapshot ? h('div', { class: 'people-snap' }, h('img', { src: host.ROOT + `/api/art/faces/snapshot/${s.id}`, alt: '', loading: 'lazy', decoding: 'async' })) : h('div', { class: 'people-snap' }, host.glyph('g-person')),
      h('div', { class: 'text' }, h('p', { class: 'title', text: s.label }), h('p', { class: 'meta', text: `${when(s.start)} · ${s.role === 'player' ? 'Played' : 'Passed by'}` }))));
    fill(holder,
      h('section', { class: 'card', 'aria-label': 'Visits a day' }, h('div', { class: 'card-head' }, h('h2', { text: 'Visits a day' }), h('span', { class: 'meta', text: 'A visit ends after 5 minutes unseen' })), h('ul', { class: 'rows' }, dayRows)),
      h('section', { class: 'card', 'aria-label': 'Latest sightings' }, h('div', { class: 'card-head' }, h('h2', { text: 'Latest sightings' })), h('ul', { class: 'rows' }, sightingRows)));
  }

  // ---- Played by ----------------------------------------------------------------------------------------------------

  async function loadPlayed() {
    fill(holder, h('p', { class: 'note inset', text: 'Reading…' }));
    try {
      const data = await host.get(host.ROOT + '/api/faces/played');
      if (view === 'played') renderPlayed(data);
    } catch (e) {
      fill(holder, h('p', { class: 'empty', text: (e && e.message) || WORDS.busy }));
    }
  }

  function renderPlayed(data) {
    const plays = Array.isArray(data && data.plays) ? data.plays : [];
    const byPerson = Array.isArray(data && data.people) ? data.people : [];
    if (!plays.length) {
      fill(holder, h('p', { class: 'empty', text: WORDS.noPlays }));
      return;
    }
    const origin = { tablet: 'on the tablet', remote: 'from the panel' };
    const playRows = plays.map((p) => h('li', { class: 'row' },
      h('div', { class: 'text' },
        h('p', { class: 'title', text: p.title || 'A piece' }),
        h('p', { class: 'meta', text: [p.label || 'No one seen at the bench', when(p.start), origin[p.origin]].filter(Boolean).join(' · ') }))));
    const personCards = byPerson.map((who) => h('section', { class: 'card', 'aria-label': who.label },
      h('div', { class: 'card-head' }, h('h2', { text: who.label })),
      h('ul', { class: 'rows' }, (Array.isArray(who.pieces) ? who.pieces : []).map((piece) => h('li', { class: 'row' },
        h('div', { class: 'text' }, h('p', { class: 'title', text: piece.title || 'A piece' }), h('p', { class: 'meta', text: `${piece.count} ${piece.count === 1 ? 'time' : 'times'} · last ${when(piece.last)}` })))))));
    fill(holder,
      h('section', { class: 'card', 'aria-label': 'Latest pieces' }, h('div', { class: 'card-head' }, h('h2', { text: 'Latest pieces' })), h('ul', { class: 'rows' }, playRows)),
      ...personCards);
  }

  // ---- Recordings ---------------------------------------------------------------------------------------------------

  let recordingDay = null;
  let playing = null;   // { url, blob } of the minute in the player

  async function loadRecordings() {
    fill(holder, h('p', { class: 'note inset', text: 'Reading…' }));
    try {
      const query = recordingDay ? `?day=${encodeURIComponent(recordingDay)}` : '';
      const data = await host.get(host.ROOT + `/api/faces/recordings${query}`);
      if (view === 'recordings') renderRecordings(data);
    } catch (e) {
      fill(holder, h('p', { class: 'empty', text: (e && e.message) || WORDS.busy }));
    }
  }

  function renderRecordings(data) {
    const days = Array.isArray(data && data.days) ? data.days : [];
    const minutes = Array.isArray(data && data.minutes) ? data.minutes : [];
    if (!days.length) {
      fill(holder, h('p', { class: 'empty', text: WORDS.noRecordings }));
      return;
    }
    recordingDay = data.day;
    const chips = h('div', { class: 'chips', role: 'group', 'aria-label': 'Day' }, days.map((d) => host.chip(dayName(d.date), d.date === data.day, () => {
      recordingDay = d.date;
      loadRecordings();
    })));
    const player = h('div', { class: 'people-player', hidden: true });
    const tiles = minutes.map((m) => {
      const tile = h('button', { class: 'people-minute', type: 'button', 'aria-label': `Play ${clock(m.start)}` },
        h('div', { class: 'people-thumb' }, m.thumb ? h('img', { src: host.ROOT + `/api/art/faces/thumb/${m.minute}`, alt: '', loading: 'lazy', decoding: 'async' }) : host.glyph('g-camera')),
        h('span', { class: 'people-minute-time', text: clock(m.start) }),
        h('span', { class: 'meta', text: m.faces ? 'Faces' : m.motion ? 'Movement' : 'Either side' }));
      tile.addEventListener('click', () => play(player, m));
      return tile;
    });
    const used = typeof data.bytes === 'number' ? `${size(data.bytes)} kept` : '';
    const cap = typeof data.cap === 'number' ? `at most ${size(data.cap)}` : '';
    fill(holder, chips, player, tiles.length ? h('div', { class: 'people-minutes' }, tiles) : h('p', { class: 'empty', text: 'Nothing recorded that day.' }),
      h('p', { class: 'note inset', text: [`Kept ${data.keepDays || 7} days`, cap, used].filter(Boolean).join(' · ') + '. No sound is recorded.' }));
  }

  /** A minute in the player: its address on the tablet's own address; through the relay, the whole file fetched first. */
  async function play(player, minute) {
    closePlayer(player);
    const address = host.ROOT + `/api/art/faces/minute/${minute.minute}.mp4`;
    const video = h('video', { class: 'people-video', controls: true, playsinline: true, preload: 'metadata', 'aria-label': `The minute from ${clock(minute.start)}` });
    const close = h('button', { class: 'text-button', type: 'button', text: 'Close' });
    close.addEventListener('click', () => closePlayer(player));
    fill(player, h('div', { class: 'people-player-head' }, h('span', { class: 'people-minute-time', text: clock(minute.start) }), close), video);
    player.hidden = false;
    if (!host.RELAYED) {
      video.src = address;
      playing = { video };
      return;
    }
    const line = h('p', { class: 'note', text: 'Fetching the minute…' });
    player.append(line);
    playing = { video };
    try {
      const blob = await host.blob(address);
      if (!playing || playing.video !== video) return;
      playing.url = URL.createObjectURL(blob);
      video.src = playing.url;
      line.remove();
    } catch (e) {
      line.textContent = (e && e.message) || "The minute couldn't be fetched.";
    }
  }

  function closePlayer(player) {
    if (playing) {
      if (playing.video) {
        playing.video.pause();
        playing.video.removeAttribute('src');
        playing.video.load();
      }
      if (playing.url) URL.revokeObjectURL(playing.url);
    }
    playing = null;
    if (player) {
      player.hidden = true;
      fill(player);
    }
  }

  // ---- The views in and out -----------------------------------------------------------------------------------------

  function enterView() {
    if (!showing) return;
    if (view === 'live') {
      fill(holder);
      readStatus().then(() => {
        if (showing && view === 'live') buildLive();
      });
    } else if (view === 'people') loadPeople();
    else if (view === 'visitors') loadVisitors();
    else if (view === 'played') loadPlayed();
    else if (view === 'recordings') loadRecordings();
  }

  function leaveView() {
    stopWatching();
    live.image = null;
    live.after = null;
    closePlayer(holder.querySelector('.people-player'));
  }

  return {
    show() {
      showing = true;
      renderSwitch();
      if (!statusRead || view !== 'live') readStatus();
      enterView();
    },
    hide() {
      showing = false;
      leaveView();
    },
    render() {
      // The state carries nothing of the camera's: this page reads its own, when it shows and when a view opens.
    },
  };
}

// ---- Small helpers --------------------------------------------------------------------------------------------------

function linkStyles(h) {
  if (document.querySelector('link[data-people-styles]')) return;
  document.head.append(h('link', { rel: 'stylesheet', href: 'people.css', 'data-people-styles': true }));
}

function storedView() {
  try {
    const value = localStorage.getItem(STORED_VIEW);
    return VIEWS.some(([key]) => key === value) ? value : 'live';
  } catch (e) {
    return 'live';
  }
}

function rememberView(key) {
  try {
    localStorage.setItem(STORED_VIEW, key);
  } catch (e) {
    // Private browsing: this page only.
  }
}

/** 14:05 */
function clock(ms) {
  return new Date(ms).toLocaleTimeString([], { hour: '2-digit', minute: '2-digit' });
}

/** "today 14:05", "yesterday 9:10", "Sat 6 Dec 14:05". */
function when(ms) {
  if (!ms) return '';
  const date = new Date(ms);
  const today = new Date();
  const start = (d) => new Date(d.getFullYear(), d.getMonth(), d.getDate()).getTime();
  const days = Math.round((start(today) - start(date)) / 86400000);
  const time = clock(ms);
  if (days === 0) return `today ${time}`;
  if (days === 1) return `yesterday ${time}`;
  return `${date.toLocaleDateString([], { weekday: 'short', day: 'numeric', month: 'short' })} ${time}`;
}

/** A day as YYYY-MM-DD on the wire, "Today", "Yesterday" or "Sat 6 Dec". */
function dayName(iso) {
  const [y, m, d] = String(iso).split('-').map(Number);
  if (!y || !m || !d) return String(iso);
  const date = new Date(y, m - 1, d);
  const today = new Date();
  const start = new Date(today.getFullYear(), today.getMonth(), today.getDate());
  const days = Math.round((start - date) / 86400000);
  if (days === 0) return 'Today';
  if (days === 1) return 'Yesterday';
  return date.toLocaleDateString([], { weekday: 'short', day: 'numeric', month: 'short' });
}

function size(bytes) {
  if (bytes >= 1e9) return `${(bytes / 1e9).toFixed(1)} GB`;
  if (bytes >= 1e6) return `${Math.round(bytes / 1e6)} MB`;
  return `${Math.max(1, Math.round(bytes / 1e3))} kB`;
}

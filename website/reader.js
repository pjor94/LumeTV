(() => {
  const $ = (s) => document.querySelector(s);
  const article = $('#article'),
    select = $('#topic'),
    results = $('#results'),
    field = $('#query');
  const sections = [...article.querySelectorAll('.manualTopic')];
  const topics = [...document.querySelectorAll('#topics a')];
  const normalize = (value) =>
    value
      .toLocaleLowerCase('it')
      .normalize('NFD')
      .replace(/[\u0300-\u036f]/g, '')
      .replace(/wi[\s-]?fi/g, 'wifi')
      .replace(/[’'–-]/g, ' ')
      .replace(/\s+/g, ' ')
      .trim();
  const el = (tag, text) => {
    const e = document.createElement(tag);
    e.textContent = text;
    return e;
  };
  const index = sections.map((section) => {
    const title = section.querySelector('h2').textContent;
    const topic = normalize(title);
    const entries = [...section.querySelectorAll('details')];
    const toggle = section.querySelector('.expand');
    toggle.hidden = false;
    const update = () =>
      (toggle.textContent = entries.every((e) => e.open) ? 'Comprimi tutto' : 'Espandi tutto');
    toggle.onclick = () => {
      const open = !entries.every((e) => e.open);
      entries.forEach((e) => (e.open = open));
      update();
    };
    entries.forEach((e) => e.addEventListener('toggle', update));
    return {
      section,
      title,
      topic,
      items: entries.map((detail) => ({
        detail,
        label: normalize(detail.querySelector('summary').textContent),
        words: normalize([title, ...[...detail.children].map((c) => c.textContent)].join(' ')),
      })),
    };
  });
  const chapters = window.LUME_CHAPTERS.map(([href, topic, title, body]) => ({
    href,
    topic,
    title,
    label: normalize(title),
    words: normalize([topic, title, body].join(' ')),
  }));

  function highlight(id) {
    topics.forEach((link) => {
      if (link.hash === '#' + id) link.setAttribute('aria-current', 'location');
      else link.removeAttribute('aria-current');
    });
    select.value = id;
  }
  // Mantieni gli argomenti nel documento, anche per la ricerca del browser.
  const canReveal = 'onbeforematch' in document.documentElement;
  function display(section) {
    for (const other of sections) {
      if (section === other) other.removeAttribute('hidden');
      else other.setAttribute('hidden', canReveal && section ? 'until-found' : '');
    }
    results.hidden = Boolean(section);
    results.replaceChildren();
    highlight(section?.id || '');
  }
  function show(shouldScroll = false) {
    const section = sections.find((s) => s.id === location.hash.slice(1)) || sections[0];
    field.value = '';
    display(section);
    $('#announce').textContent = section.querySelector('h2').textContent;
    if (shouldScroll && $('.guideTools').getBoundingClientRect().top < 90) {
      $('.guideTools').scrollIntoView({ behavior: 'instant', block: 'start' });
    }
  }
  for (const section of sections) {
    section.addEventListener('beforematch', (event) => {
      if (event.target !== section) return;
      history.replaceState(null, '', '#' + section.id);
      show();
    });
  }
  function navigate(id) {
    if (location.hash === '#' + id) show(true);
    else location.hash = id;
  }
  select.onchange = () => navigate(select.value);
  document.addEventListener('click', (event) => {
    const a = event.target.closest('a');
    if (!a || event.ctrlKey || event.metaKey || event.shiftKey || a.pathname !== location.pathname) return;
    const id = a.hash.slice(1);
    if (!sections.some((section) => section.id === id)) return;
    event.preventDefault();
    navigate(id);
  });
  window.addEventListener('hashchange', () => {
    if (!location.hash || sections.some((s) => '#' + s.id === location.hash)) show(true);
  });

  function search() {
    if (!field.value.trim()) {
      show();
      return;
    }
    const query = normalize(field.value);
    const tokens = query.split(/\s+/);
    const useful = tokens.filter((word) => !/^(a|al|alla|come|con|da|del|della|di|e|il|in|la|le|lo|per|posso|su|sul|sulla|un|una|usare)$/.test(word));
    const keys = useful.length ? useful : tokens;
    const matches = (text) => keys.every((word) => text.includes(word));
    const rank = (label) => label === query ? 3 : label.includes(query) ? 2 : matches(label) ? 1 : 0;
    const bestTitle = (a, b) => rank(b.label) - rank(a.label);
    display(null);
    const title = el('h2', 'Risultati');
    const clear = el('button', 'Cancella ricerca');
    clear.className = 'more expand';
    clear.onclick = () => {
      show();
      field.focus();
    };
    results.append(title, clear);
    let count = 0;
    const groups = index.map((group) => {
      const items = group.items.filter((item) => matches(item.words)).sort(bestTitle);
      return { ...group, items, score: rank(group.topic) * 4 + rank(items[0]?.label || '') };
    }).sort((a, b) => b.score - a.score);
    for (const group of groups) {
      if (!group.items.length) continue;
      const link = el('a', group.title);
      link.href = '#' + group.section.id;
      const h = el('h3', '');
      h.append(link);
      results.append(h);
      for (const { detail } of group.items) {
        const copy = detail.cloneNode(true);
        copy.open = count === 0;
        results.append(copy);
        count++;
      }
    }
    const related = chapters.filter((item) => matches(item.words)).sort(bestTitle);
    if (related.length) {
      results.append(el('h3', 'Nelle guide di approfondimento'));
      for (const result of related) {
        const link = el('a', result.topic + ' · ' + result.title + ' →');
        link.href = result.href;
        link.className = 'more guideResult';
        results.append(link);
        count++;
      }
    }
    title.textContent = !count ? 'Nessun risultato' : count === 1 ? 'Un risultato' : count + ' risultati';
    document.querySelector('#announce').textContent = title.textContent;
    if (!count) results.append(el('p', 'Prova “telecomando”, “liste”, “VOD” o “backup”.'));
  }
  field.addEventListener('input', search);
  show();
})();

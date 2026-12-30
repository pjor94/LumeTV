(() => {
  const $ = (selector) => document.querySelector(selector);
  const search = $('#findVersion');
  const buttons = [...document.querySelectorAll('.archiveBar button')];
  const order = $('.sortReleases');
  const list = $('.versionList');
  const normalize = (s) =>
    s
      .toLocaleLowerCase('it')
      .normalize('NFD')
      .replace(/[\u0300-\u036f]/g, '')
      .replace(/[-\s]+/g, ' ')
      .trim();
  let ascending = false;
  let filter = 'all';

  const rows = [...list.children].map((row) => ({
    row,
    group: row.classList.contains('testBuild') ? 'preview' : 'stable',
    text: normalize(
      [
        row.id,
        row.querySelector('time').dateTime,
        row.querySelector('.buildTitle').textContent,
        row.querySelector('.buildInfo p').textContent,
      ].join(' '),
    ),
  }));

  function update() {
    const terms = normalize(search.value).split(' ');
    let count = 0;
    for (const { row, group, text } of rows) {
      row.hidden = (filter !== 'all' && group !== filter) || !terms.every((term) => text.includes(term));
      if (!row.hidden) count++;
    }
    buttons.forEach((b) => b.setAttribute('aria-pressed', b.value === filter));
    $('#versionCount').textContent =
      count === 0 ? 'Nessuna versione trovata' : count === 1 ? '1 versione' : count + ' versioni';
    $('.noVersions').hidden = count !== 0;
    order.hidden = count < 2;
  }
  function sort() {
    const ordered = ascending ? [...rows].reverse() : rows;
    list.replaceChildren(...ordered.map((entry) => entry.row));
    order.firstChild.textContent = ascending ? 'Dalla meno recente ' : 'Dalla più recente ';
    order.classList.toggle('ascending', ascending);
  }

  search.addEventListener('input', update);
  buttons.forEach((b) =>
    b.addEventListener('click', () => {
      filter = b.value;
      update();
    }),
  );
  order.addEventListener('click', () => {
    ascending = !ascending;
    sort();
  });
  $('.noVersions button').addEventListener('click', () => {
    search.value = '';
    filter = 'all';
    update();
    search.focus();
  });
  $('.archiveBar').hidden = false;
  $('.archiveSummary').hidden = false;
  sort();
  update();
})();

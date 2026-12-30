(() => {
  const details = [...document.querySelectorAll('.featureArticle details')];
  const toggle = document.querySelector('.toggleChapters');
  const chapters = [...document.querySelectorAll('.featureArticle section')];
  const links = [...document.querySelectorAll('.featureIndex nav a')];
  const updateToggle = () =>
    (toggle.textContent = details.every((d) => d.open)
      ? 'Comprimi tutte le istruzioni'
      : 'Espandi tutte le istruzioni');
  toggle.hidden = false;
  toggle.addEventListener('click', () => {
    const open = !details.every((d) => d.open);
    details.forEach((d) => (d.open = open));
    updateToggle();
  });
  details.forEach((d) => d.addEventListener('toggle', updateToggle));
  // Apri direttamente la risposta scelta nei risultati della guida.
  function showAnswer() {
    const answer = document.getElementById(location.hash.slice(1));
    if (!answer?.matches('#domande details')) return;
    answer.open = true;
    answer.scrollIntoView({ block: 'start', behavior: 'instant' });
  }
  window.addEventListener('hashchange', showAnswer);
  showAnswer();
  let active;
  function highlight() {
    const chapter =
      chapters.filter((s) => s.getBoundingClientRect().top <= Math.max(145, innerHeight * 0.28)).pop() ||
      chapters[0];
    if (active === chapter) return;
    active = chapter;
    for (const link of links) {
      if (link.hash === '#' + chapter.id) link.setAttribute('aria-current', 'location');
      else link.removeAttribute('aria-current');
    }
  }
  addEventListener('scroll', highlight, { passive: true });
  addEventListener('resize', highlight);
  highlight();
})();

(() => {
  const icons = {
    share: '<circle cx="18" cy="5" r="3"/><circle cx="6" cy="12" r="3"/><circle cx="18" cy="19" r="3"/><path d="m8.6 10.5 6.8-4m-6.8 7 6.8 4"/>',
    star: '<path d="m12 2 3.1 6.5 7.1 1-5.2 5 1.3 7L12 18l-6.3 3.5 1.3-7-5.2-5 7.1-1z"/>',
    search: '<circle cx="10.5" cy="10.5" r="7"/><path d="m16 16 5 5"/>',
    down: '<path d="M12 3v12m-5-5 5 5 5-5M4 15v4a2 2 0 0 0 2 2h12a2 2 0 0 0 2-2v-4"/>',
    play: '<path d="M6 4.8c0-1 .9-1.6 1.8-1.1l12 7.2c.9.5.9 1.7 0 2.2l-12 7.2C6.9 20.8 6 20.2 6 19.2Z" fill="currentColor" stroke="none"/>',
    prev: '<path d="m15 6-6 6 6 6"/>',
    next: '<path d="m9 6 6 6-6 6"/>',
    expand: '<path d="M4 10V4h6m4 0h6v6m0 4v6h-6m-4 0H4v-6"/>',
    left: '<path d="M20 12H4m7 7-7-7 7-7"/>',
    right: '<path d="M4 12h16m-7 7 7-7-7-7"/>',
    up: '<path d="M5 19 19 5M6 5h13v13"/>',
    tv: '<rect x="2" y="4" width="20" height="14" rx="2.4"/><path d="M8 21h8M12 18v3"/>',
    guide:
      '<rect x="2" y="3" width="20" height="18" rx="2.4"/><path d="M2 9h20M2 15h20M9 3v6m6 0v6m-7 0v6"/>',
    video:
      '<rect x="2" y="4" width="20" height="16" rx="3"/><path d="m10 8.8 5 3.2-5 3.2z" fill="currentColor" stroke-width="1.2"/>',
    radio:
      '<circle cx="12" cy="12" r="2" fill="currentColor"/><path d="M7.7 7.7a6 6 0 0 0 0 8.6m8.6 0a6 6 0 0 0 0-8.6M4.6 4.6a10.5 10.5 0 0 0 0 14.8m14.8 0a10.5 10.5 0 0 0 0-14.8"/>',
    remote:
      '<rect x="6" y="1.8" width="12" height="20.4" rx="4"/><circle cx="12" cy="8" r="2.8"/><path d="M10 15h4m-4 3h4"/>',
    phone: '<rect x="6" y="2" width="12" height="20" rx="3"/><path d="M11 18.5h2"/>',
    menu: '<path d="M3 8h18M3 16h18"/>',
    close: '<path d="M6 6l12 12M6 18 18 6"/>',
    heart: '<path d="M12 21S2 15.2 2 8.8C2 3.8 8 1.4 12 6c4-4.6 10-2.2 10 2.8C22 15.2 12 21 12 21Z"/>',
    check: '<path d="m4 12 6 6 10-12"/>',
    circle:
      '<circle cx="12" cy="12" r="9.5"/><path d="m10 8.5 5 3.5-5 3.5z" fill="currentColor" stroke-width="1"/>',
    cast: '<path d="M2 6V5q0-2 2-2h16q2 0 2 2v12q0 2-2 2h-4M2 10a11 11 0 0 1 11 11M2 15a6 6 0 0 1 6 6"/><circle cx="3" cy="20" r="1" fill="currentColor"/>',
    arrowDown: '<path d="M12 4v16m7-7-7 7-7-7"/>',
    git: '<path stroke="none" fill="currentColor" d="M12 1C5.92 1 1 5.92 1 12c0 4.86 3.15 8.98 7.52 10.43.55.1.75-.24.75-.53v-2.05c-3.06.66-3.71-1.29-3.71-1.29-.5-1.27-1.22-1.61-1.22-1.61-1-.68.08-.67.08-.67 1.1.08 1.68 1.13 1.68 1.13.98 1.68 2.58 1.2 3.21.92.1-.71.38-1.2.7-1.48-2.44-.28-5.01-1.22-5.01-5.44 0-1.2.43-2.18 1.13-2.95-.11-.28-.49-1.4.11-2.91 0 0 .92-.29 3.03 1.13A10.7 10.7 0 0 1 12 6.31q1.4 0 2.75.37c2.1-1.42 3.02-1.13 3.02-1.13.61 1.51.23 2.63.11 2.91.71.77 1.13 1.75 1.13 2.95 0 4.23-2.58 5.16-5.03 5.43.4.34.75 1.01.75 2.04v3.02c0 .29.2.64.76.53A11 11 0 0 0 12 1"/>',
  };
  const icon = (n) =>
    '<svg width="24" height="24" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true">' +
    icons[n] +
    '</svg>';

  function fillIcons(root) {
    root.querySelectorAll('[data-icon]').forEach((node) => {
      node.outerHTML = icon(node.dataset.icon);
    });
  }
  fillIcons(document);
  document.querySelectorAll('template').forEach((template) => fillIcons(template.content));
  // I collegamenti esterni si aprono fuori dai riquadri dell’anteprima.
  if (window.self !== window.top) {
    document.querySelectorAll('a[href^="https://"]').forEach((a) => {
      a.target = '_blank';
      a.rel = 'noopener';
    });
  }
  const mast = document.querySelector('.mast');
  const menu = mast.querySelector('#menu');
  const hamburger = mast.querySelector('.hamb');
  function toggleMenu(show) {
    mast.classList.toggle('open', show);
    hamburger.setAttribute('aria-expanded', String(show));
    hamburger.setAttribute('aria-label', show ? 'Chiudi il menu' : 'Apri il menu');
    hamburger.innerHTML = icon(show ? 'close' : 'menu');
  }
  hamburger.addEventListener('click', () => {
    const show = !mast.classList.contains('open');
    toggleMenu(show);
    if (show) menu.querySelector('a').focus({ preventScroll: true });
  });
  document.addEventListener('keydown', (e) => {
    if (e.key === 'Escape' && mast.classList.contains('open')) {
      toggleMenu(false);
      hamburger.focus();
    }
  });
  document.addEventListener('click', (e) => {
    if (mast.classList.contains('open') && !e.composedPath().includes(hamburger)) toggleMenu(false);
  });
  mast.addEventListener('focusout', (e) => {
    if (e.relatedTarget && !mast.contains(e.relatedTarget)) toggleMenu(false);
  });
  const mq = window.matchMedia('(min-width: 861px)');
  mq.addEventListener('change', () => toggleMenu(false));
  const scrollHeader = () => mast.classList.toggle('compact', scrollY > 94);
  window.addEventListener('scroll', scrollHeader, { passive: true });
  scrollHeader();
  if (document.body.classList.contains('guide'))
    menu.querySelector('[href="guida.html"]').setAttribute('aria-current', 'page');
})();

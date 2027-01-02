(() => {
  const $ = (s) => document.querySelector(s);
  const all = (s) => [...document.querySelectorAll(s)];

  const images = [
    ['catalogo', 'Catalogo Lume', 'catalogo-lume-tv.png', '28 dicembre 2026'],
    ['liste', 'Le mie liste', 'tv-liste.webp'],
    ['url', 'Aggiungi URL', 'tv-url.webp'],
    ['vod', 'Video on demand', 'tv-vod.webp'],
    ['servizi', 'Seleziona servizi', 'tv-servizi.png', 'Lume TV · Beta 12'],
    ['filtri', 'Filtri video', 'tv-filtri.png', 'Lume TV · Beta 12'],
    ['profili', 'Profili Video', 'tv-profili.png'],
    ['film', 'Scheda di un film', 'tv-film.webp'],
    ['serie', 'Stagioni ed episodi', 'tv-serie.webp'],
    ['guida', 'Guida TV', 'tv-guida.png'],
    ['programma', 'Scheda del programma', 'tv-programma.png'],
    ['scopri', 'Cosa guardare', 'tv-scopri.webp'],
    ['sfoglia', 'Cambio canale', 'tv-sfoglia.webp'],
    ['info', 'Programma in onda', 'tv-info.webp'],
    ['radio', 'Radio', 'tv-radio.webp'],
    ['canali', 'Griglia dei canali', 'tv-catalogo.webp'],
    ['viste', 'Viste del catalogo', 'viste.png', 'Lume TV 0.17.0'],
    ['ora-dopo', 'Ora e Dopo', 'ora-e-dopo.png'],
    ['opzioni', 'Opzioni', 'tv-opzioni.webp', 'Lume TV 0.17.0'],
    ['mobile-catalogo', 'Catalogo Lume', 'catalogo-lume-telefono.png', '28 dicembre 2026'],
    ['mobile-telecomando', 'Telecomando in diretta', 'mobile-telecomando.png'],
    ['mobile-telecomando-vod', 'Telecomando per i video', 'mobile-telecomando-vod.png'],
    ['mobile-telecomando-opzioni', 'Opzioni del telecomando', 'mobile-telecomando-opzioni.png'],
    ['mobile-liste', 'Aggiungi lista', 'mobile-liste.webp'],
    ['mobile-gestione', 'Gestisci la lista', 'mobile-gestione.webp'],
    ['mobile-lettura', 'Riconoscimento VOD', 'mobile-lettura.webp'],
    ['mobile-vod', 'Video on demand', 'mobile-vod.webp'],
    ['mobile-servizi', 'Seleziona servizi', 'mobile-servizi.png', 'Lume TV · Beta 12'],
    ['mobile-filtri', 'Filtri video', 'mobile-filtri.png', 'Lume TV · Beta 12'],
    ['mobile-profili', 'Profili Video', 'mobile-profili.png'],
    ['mobile-guida', 'Guida TV', 'mobile-guida.png'],
    ['mobile-programma', 'Avviso per un programma', 'mobile-programma.png'],
    ['mobile-scopri', 'Scopri', 'mobile-scopri.webp'],
    ['mobile-radio', 'Radio', 'mobile-radio.webp'],
    ['mobile-diretta', 'Player', 'mobile-diretta.webp'],
    ['telefono', 'Elenco dei canali', 'telefono.webp'],
  ].map(([id, title, src, caption = 'Dati di esempio']) => ({
    id,
    title,
    caption,
    src: 'assets/' + src,
    phone: id === 'telefono' || id.startsWith('mobile-'),
  }));
  const circular = (index, len) => (index + len) % len;

  function swipe(node, step) {
    let start;
    node.addEventListener(
      'touchstart',
      (event) => {
        const point = event.touches[0];
        start = event.touches.length === 1 ? [point.clientX, point.clientY] : null;
      },
      { passive: true },
    );
    node.addEventListener('touchend', (event) => {
      if (!start) return;
      const point = event.changedTouches[0],
        dx = point.clientX - start[0],
        dy = point.clientY - start[1];
      if (Math.abs(dx) > 48 && Math.abs(dx) > 2 * Math.abs(dy)) step(dx < 0 ? 1 : -1);
      start = null;
    });
  }
  window.LumeGallery = { circular, swipe };
  const gallery = $('#gallery');
  const galleryTabs = all('.galleryTabs button');
  let current = 0;
  function displayImage(index, variant) {
    current = circular(index, images.length);
    const image = images[current];
    const set = images.filter((i) => i.phone === image.phone);
    $('#galleryTitle').textContent = image.title;
    $('#galleryImg').alt = image.title + ' su ' + (image.phone ? 'smartphone Android' : 'Android TV');
    $('#galleryImg').classList.toggle('landscape', !image.phone || image.id === 'mobile-diretta');
    $('#galleryImg').src = variant || image.src;
    $('#screenLabel').textContent = set.indexOf(image) + 1 + ' di ' + set.length + ' · ' + image.caption;
    $('#openShot').href = variant || image.src;
    galleryTabs.forEach((btn, i) => btn.setAttribute('aria-pressed', Boolean(i) === image.phone));
    all('.gallerySteps button').forEach((btn, i) => {
      btn.hidden = images[i].phone !== image.phone;
      btn.setAttribute('aria-pressed', i === current);
    });
  }
  images.forEach((image, i) => {
    const dot = document.createElement('button');
    dot.setAttribute('aria-label', image.title);
    dot.addEventListener('click', () => displayImage(i));
    $('.gallerySteps').append(dot);
  });
  function advance(delta) {
    const indices = images
      .map((image, i) => (image.phone === images[current].phone ? i : -1))
      .filter((i) => i !== -1);
    displayImage(indices[circular(indices.indexOf(current) + delta, indices.length)]);
  }
  function switchDevice(phone) {
    if (images[current].phone === phone) return;
    const topic = images[current].id.replace(/^mobile-/, '');
    const partner = topic.startsWith('telecomando') ? 'info' :
      topic === 'info' ? 'mobile-telecomando' : (phone ? 'mobile-' : '') + topic;
    const paired = images.findIndex((image) => image.id === partner);
    displayImage(paired < 0 ? images.findIndex((image) => image.phone === phone) : paired);
  }
  galleryTabs.forEach((btn, i) => (btn.onclick = () => switchDevice(Boolean(i))));
  all('[data-preview]').forEach(
    (btn) =>
      (btn.onclick = (event) => {
        if (event.ctrlKey || event.metaKey || event.shiftKey || !gallery.showModal) return;
        event.preventDefault();
        const mobileIntro =
          btn.matches('.trailer, .spread .more, [data-mobile]') && matchMedia('(max-width: 760px)').matches;
        const id = mobileIntro ? btn.dataset.mobile || 'mobile-catalogo' : btn.dataset.preview;
        displayImage(images.findIndex((image) => image.id === id), btn.matches('.phone') && btn.getAttribute('href'));
        gallery.showModal();
        $('[data-close]').focus();
      }),
  );
  all('[data-shift]').forEach((b) => (b.onclick = () => advance(Number(b.dataset.shift))));
  $('[data-close]').onclick = () => gallery.close();
  gallery.addEventListener('click', (e) => {
    if (e.target !== gallery) return;
    const box = gallery.getBoundingClientRect();
    if (e.clientX < box.left || e.clientX > box.right || e.clientY < box.top || e.clientY > box.bottom)
      gallery.close();
  });
  gallery.addEventListener('keydown', (e) => {
    if (['ArrowLeft', 'ArrowRight'].includes(e.key)) {
      e.preventDefault();
      advance(e.key === 'ArrowRight' ? 1 : -1);
    }
  });
  swipe($('.galleryBody'), advance);
  window.addEventListener('hashchange', () => {
    if (gallery.open) gallery.close();
  });
})();

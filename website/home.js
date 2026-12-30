(() => {
  const $ = (s) => document.querySelector(s);
  const all = (s) => [...document.querySelectorAll(s)];

  // Condividi la home pubblica anche quando l’anteprima è aperta da disco.
  const share = $('#shareLume');
  const status = $('#shareStatus');
  const address = $('#shareAddress');
  const url = $('link[rel="canonical"]').href;
  share.hidden = false;
  share.onclick = async () => {
    status.textContent = '';
    address.hidden = true;
    if (navigator.share) {
      try {
        await navigator.share({
          title: 'Lume TV',
          text: 'Guarda la TV italiana in chiaro e ascolta la radio con Lume TV su Android TV, Google TV e smartphone Android.',
          url,
        });
        return;
      } catch (error) {
        if (error.name === 'AbortError') return;
      }
    }
    try {
      await navigator.clipboard.writeText(url);
      status.textContent = 'Link copiato. Incollalo nel messaggio da inviare.';
    } catch {
      status.textContent = 'Copia questo indirizzo per condividerlo.';
      address.value = url;
      address.hidden = false;
      address.focus();
      address.select();
    }
  };

  const { circular, swipe } = window.LumeGallery;
  const photos = all('#sfondo img'),
    steps = all('#steps button');
  let scene = 0;
  function switchScene(i) {
    scene = circular(i, photos.length);
    photos.forEach((img, j) => {
      img.classList.toggle('current', j === scene);
      steps[j].classList.toggle('active', j === scene);
      steps[j].setAttribute('aria-pressed', j === scene);
    });
  }
  steps.forEach((b, i) => (b.onclick = () => switchScene(i)));
  all('.move button').forEach((b, i) => (b.onclick = () => switchScene(scene + (i ? 1 : -1))));
  swipe($('.splash'), (delta) => switchScene(scene + delta));

  // La demo usa solo schermate e immagini locali. Nessun dispositivo viene contattato.
  const programmes = [
    ['vetta', 'Oltre le vette', '11:30', '12:30', 15, ''],
    ['onda', 'Dentro l’onda', '11:15', '12:15', 40, '-sport'],
    ['cucina', 'Mani in pasta', '11:30', '12:45', 12, '-cucina'],
    ['suono', 'Suoni di sera', '11:00', '12:30', 43, '-musica'],
    ['orizzonte', 'L’ultimo faro', '11:30', '12:30', 15, '-cinema'],
  ];
  const back = $('[data-command="back"]'), next = $('[data-command="next"]');
  const pause = $('[data-command="pause"]'), modes = all('[data-mode]');
  const phone = $('.deviceDemo .phone');
  const length = 6344;
  let channel = 0, position = 1926, video = false, paused = false;
  const clock = (s) => new Date(s * 1000).toISOString().slice(s >= 3600 ? 11 : 14, 19);
  function paintTime() {
    $('.progress span').textContent = clock(position);
    $('.progress i').style.width = position * 100 / length + '%';
  }
  function showProgramme() {
    const [still, title, start, end, fraction, variant] = video
      ? ['orizzonte', 'Agosto', clock(position), clock(length), position * 100 / length, '-vod']
      : programmes[channel];
    const label = paused ? 'In pausa' : video ? 'Video' : 'In diretta';
    const file = 'assets/mobile-telecomando' + variant + '.png';
    if (phone.getAttribute('href') !== file) {
      phone.href = file;
      phone.querySelector('img').src = file;
    }
    phone.dataset.preview = video ? 'mobile-telecomando-vod' : 'mobile-telecomando';
    $('.duo').classList.toggle('paused', paused);
    $('.duo').classList.toggle('videoDemo', video);
    $('.programImage').src = 'assets/' + still + '.webp';
    $('.caption strong').textContent = title;
    $('.caption .on').textContent = label;
    $('.progress span').textContent = start;
    $('.progress span:last-child').textContent = end;
    $('.progress i').style.width = fraction + '%';
    pause.textContent = paused ? 'Riprendi' : 'Pausa';
    $('#demoState').textContent = [title, label, video ? start : ''].join(' ');
    back.disabled = video && !position;
    next.disabled = video && position === length;
  }
  function change(delta) {
    if (video) {
      position = Math.max(0, Math.min(length, position + (delta < 0 ? -10 : 30)));
      if (position === length) paused = true;
    } else {
      paused = false;
      channel = circular(channel + delta, programmes.length);
      if (!matchMedia('(prefers-reduced-motion: reduce)').matches)
        $('.show').animate([{ opacity: 0.36 }, { opacity: 1 }], { duration: 260, easing: 'ease-out' });
    }
    showProgramme();
  }
  modes.forEach((mode) => {
    mode.onclick = () => {
      if (mode.getAttribute('aria-pressed') === 'true') return;
      modes.forEach((m) => m.setAttribute('aria-pressed', m === mode));
      video = mode.dataset.mode === 'vod';
      paused = false;
      if (position === length) position = 0;
      back.textContent = video ? '−10 s' : 'CH −';
      next.textContent = video ? '+30 s' : 'CH +';
      back.setAttribute('aria-label', video ? 'Indietro di 10 secondi' : 'Canale precedente');
      next.setAttribute('aria-label', video ? 'Avanti di 30 secondi' : 'Canale successivo');
      showProgramme();
    };
  });
  back.onclick = () => change(-1);
  next.onclick = () => change(1);
  pause.onclick = () => {
    if (video && position === length) position = 0;
    paused = !paused;
    showProgramme();
  };
  // Il contatore avanza solo nella demo Video, mentre è visibile.
  let timer;
  function tick() {
    if (document.hidden || !video || paused) return;
    if (++position >= length) {
      paused = true;
      showProgramme();
    } else {
      back.disabled = false;
      paintTime();
    }
  }
  new IntersectionObserver(([entry]) => {
    clearInterval(timer);
    if (entry.isIntersecting) timer = setInterval(tick, 1000);
  }).observe($('.deviceDemo'));

  for (const b of all('[data-show]')) {
    b.addEventListener('click', () => {
      for (const other of all('[data-show]')) {
        other.setAttribute('aria-expanded', b === other);
        document.getElementById(other.getAttribute('aria-controls')).hidden = b !== other;
      }
      $('#shot').src = b.dataset.image;
      $('#shot').alt = b.textContent.trim() + ' su Android TV';
      $('.focusImage').dataset.preview = b.dataset.show;
    });
  }
  window.addEventListener('hashchange', () => {
    if (location.hash === '#catalogo') $('[data-show="catalogo"]').click();
  });
  const platforms = all('.platform button');
  function install(selected) {
    platforms.forEach((b) => {
      b.setAttribute('aria-pressed', b === selected);
      document.getElementById(b.getAttribute('aria-controls')).hidden = b !== selected;
    });
  }
  platforms.forEach((b) => (b.onclick = () => install(b)));
  install(platforms[matchMedia('(max-width: 760px)').matches ? 1 : 0]);
})();

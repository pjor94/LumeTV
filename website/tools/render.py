#!/usr/bin/env python3
"""Build a self-contained Lume TV site. No network, external libraries or publishing."""
import argparse
from datetime import date
from html import escape
import json
import os
from pathlib import Path
import re
from urllib.parse import urlsplit
from xml.etree import ElementTree as ET

TOOLS = Path(__file__).resolve().parent
GITHUB = 'https://github.com/pjor94/LumeTV'
DEFAULT_BASE = 'https://pjor94.github.io/LumeTV/'
MONTHS = 'gennaio febbraio marzo aprile maggio giugno luglio agosto settembre ottobre novembre dicembre'.split()
PAGES = {
    'index': ('Lume TV', 'Lume TV per Android TV e smartphone | Dirette, IPTV e VOD',
              'Guarda gratis la TV italiana e ascolta la radio su Android. Importa liste M3U o prova la beta di Lume TV per cercare film e serie anche senza lista IPTV.'),
    'guida': ('Guida', 'Guida Lume TV | Canali, telecomando, liste e profili',
              'Trova istruzioni per Android TV, Google TV e smartphone. Collega i dispositivi, organizza canali e video, configura il player e crea un backup.'),
    'versioni': ('Versioni', 'Versioni stabili e beta di Lume TV | APK e novità',
                 'Cerca una versione stabile o beta di Lume TV per Android. Confronta le novità e scarica i file APK, le impronte SHA-256 e i sorgenti ufficiali.'),
    'progetto': ('Progetto', 'Lume TV | Progetto open source, privacy e licenze',
                 'Scopri quali dati Lume TV conserva sul dispositivo, come funzionano le sorgenti e dove trovare codice, licenze, crediti e assistenza.'),
}
FEATURE = {
    'catalogo-lume': dict(label='Catalogo Lume', key='catalogo', action='Come aprire un canale',
        tv='catalogo-lume-tv.png', phone='catalogo-lume-telefono.png',
        alt_tv='Griglia del Catalogo Lume su Android TV con Rai 1 e il programma successivo',
        alt_phone='Canali del Catalogo Lume sul telefono con orari e preferiti',
        caption='Catalogo Lume su TV e smartphone · Palinsesto del 28 dicembre 2026',
        extra_source='. Per le condizioni di accesso, vedi <a href="progetto.html#diritti">Sorgenti e diritti</a>'),
    'liste-iptv': dict(label='Liste IPTV', key='liste', action='Come importare una lista',
        tv='tv-liste.webp', phone='mobile-liste.webp',
        alt_tv='Le mie liste con una sorgente di esempio e i pulsanti Importa file e Aggiungi URL',
        alt_phone='Aggiungi lista sul telefono con nome, indirizzo e selettore TV o Radio',
        caption='Le mie liste su TV e smartphone · Sorgente di esempio',
        extra_source=' e le <a href="'+GITHUB+'/blob/main/docs/personal-playlists.md">specifiche delle liste personali</a>'),
    'video-on-demand': dict(label='Film e serie VOD', key='vod', action='Esplora il catalogo',
        tv='tv-vod.webp', phone='mobile-vod.webp',
        alt_tv='Libreria Video su TV con film in evidenza e locandine della lista personale',
        alt_phone='Serie in evidenza e film nella sezione Video su smartphone',
        caption='Libreria Video su TV e smartphone · Titoli di esempio',
        extra_source=', la <a href="'+GITHUB+'/blob/main/docs/PROFILI-VIDEO.md">guida ai profili</a> e i <a href="progetto.html#crediti">crediti TMDB</a>'),
    'telecomando': dict(label='Telecomando', key='telecomando', action='Come collegare il telefono',
        tv='tv-info.webp', phone='mobile-telecomando.png',
        alt_tv='Oltre le vette in diretta su Android TV con orario, programma successivo e opzioni',
        alt_phone='Telecomando sullo smartphone collegato alla TV del soggiorno con frecce, OK, cambio canale e pausa',
        caption='La diretta sulla TV e i comandi sul telefono · Programma di esempio',
        extra_source='. Per i dati condivisi tra i due dispositivi, vedi <a href="progetto.html#privacy">Privacy</a>'),
}
ILLUSTRATIONS = {
    'guida-tv': ('guida', 'tv-guida.png', 'Guida TV con orari e programmi delle emittenti'),
    'radio': ('radio', 'tv-radio.webp', 'Stazioni radio su Android TV'),
    'importazione': ('url','tv-url.webp','Aggiungi URL con un indirizzo M3U di esempio'),
    'servizi-video': ('servizi', 'tv-servizi.png', 'Video → Servizi con i sei servizi gratuiti attivi su Android TV'),
    'ordina-e-filtra': ('filtri', 'tv-filtri.png', 'Filtri per anno, durata, genere, cast e regia su Android TV'),
    'film-e-serie': ('serie','tv-serie.webp','Stagioni ed episodi nella scheda della serie'),
    'profili': ('profili','tv-profili.png','Profili Video, impostazioni per bambini e sincronizzazione con il telefono'),
    'tmdb': ('film','tv-film.webp','Scheda del film con trama, Guarda e La mia lista'),
}
MORE = {
    'diretta':'catalogo-lume', 'guida':'catalogo-lume#guida-tv', 'radio':'catalogo-lume#radio',
    'video':'video-on-demand', 'liste':'liste-iptv', 'profili':'video-on-demand#profili',
    'telecomando':'telecomando', 'dati':'liste-iptv#backup', 'aggiornamenti':'versioni'
}
CONTEXT_LINKS = {
    'catalogo-unificato': [('guida.html#aggiornamenti', 'Come partecipare al programma beta')],
    'servizi-video': [('progetto.html#privacy', 'Quali dati usa il catalogo')],
    'ordina-e-filtra': [('#tmdb', 'Informazioni da TMDB')],
    'invio-alla-tv': [('telecomando.html#abbinamento', 'Come abbinare il telefono')],
    'sincronizzazione': [('telecomando.html#guarda-sulla-tv', 'Come usare Guarda sulla TV')],
    'liste-e-profili': [('liste-iptv.html#invio-alla-tv', 'Invio e verifica della lista'),
                        ('video-on-demand.html#sincronizzazione', 'Quali dati si sincronizzano')],
    'comandi': [('index.html#prova-telecomando', 'Prova i comandi nella demo')],
    'accessi': [('progetto.html#privacy', 'Privacy dei dispositivi abbinati')],
}


def template(name, **values):
    html = (TOOLS / 'templates' / (name + '.html')).read_text(encoding='utf-8')
    return re.sub(r'\{\{(\w+)\}\}', lambda m: values[m[1]], html)


def script_data(site, filename, variable):
    text = (site / filename).read_text(encoding='utf-8')
    return json.loads(text.split('window.' + variable + ' = ', 1)[1].strip().removesuffix(';'))


def js_json(value):
    return json.dumps(value, ensure_ascii=False, separators=(',', ':')).replace('<', '\\u003c')


def size_text(size):
    return f'{size / 1e6:.2f}'.rstrip('0').rstrip('.').replace('.', ',') + ' MB'


def file_link(asset, label, release):
    if not release.get(asset):
        return ''
    return f'<a data-asset="{asset}" href="{escape(release[asset])}">{label}</a>'


def version_row(r):
    v = escape(r['version'])
    d = date.fromisoformat(r['date'])
    label = 'Sviluppo' if r['dev'] else 'Beta' if r['beta'] else 'Stabile'
    css = 'build testBuild' if r['beta'] or r['dev'] else 'build'
    links = ''.join(file_link(k, t, r) for k, t in [
        ('url','Note su GitHub <i data-icon="up"></i>'), ('source','Sorgenti ZIP'), ('checksum','Checksum')])
    digest = ''
    if r.get('sha256'):
        digest = f'<div class="fingerprint">SHA-256 del file APK<code>{escape(r["sha256"])}</code></div>'
    apk = ''
    if r.get('apk'):
        size = '· ' + size_text(r['size']) if r.get('size') else ''
        apk = f'''<a data-asset="apk" class="archiveDownload" aria-label="Scarica APK di Lume TV {v}"
          href="{escape(r['apk'])}"><i data-icon="down"></i> APK <span>{size}</span></a>'''
    return f'''<li class="{css}" id="{escape(r['tag'])}">
      <div class="buildTitle"><h2>{v}</h2><div>
        <time datetime="{d}">{d.day} {MONTHS[d.month-1]} {d.year}</time> <span>{label}</span>
      </div></div>
      <div class="buildInfo"><p>{escape(r['notes'])}</p>
        <details><summary aria-label="Dettagli e sorgenti di Lume TV {v}">Dettagli e sorgenti</summary>
          <div class="buildFiles">{links}</div>{digest}
        </details>
      </div>{apk}
    </li>'''


def item_html(item, opened):
    parts = [f'<details{" open" if opened else ""}><summary>{escape(item["title"])}</summary>',
             f'<p>{escape(item["text"])}</p>']
    for key, name in [('tv','Android TV e Google TV'),('phone','Smartphone')]:
        if item.get(key):
            parts.append(f'<p><strong>{name}</strong>{escape(item[key])}</p>')
    return ''.join(parts) + '</details>'


def manual(pages):
    items = json.loads((TOOLS / 'guida.json').read_text(encoding='utf-8'))
    nav, options, chapters = [], [], []
    for i, t in enumerate(items):
        key, title = t['id'], escape(t['title'])
        nav.append(f'<a href="#{key}">{title}</a>')
        options.append(f'<option value="{key}">{title}</option>')
        section = ''.join(item_html(s, j == 0) for j,s in enumerate(t['sections']))
        link = ''
        if key in MORE:
            slug, sep, suffix = MORE[key].partition('#')
            link = f'<a href="{slug}.html{sep}{suffix}" class="more relatedGuide">Approfondisci · {pages[slug][0]} →</a>'
        nxt = items[(i+1) % len(items)]
        chapters.append(f'''<section id="{key}" class="manualTopic">
          <h2>{title}</h2><p>{escape(t['lead'])}</p>{link}
          <button type="button" class="more expand" hidden>Espandi tutto</button>
          {section}
          <a class="more next" href="#{nxt['id']}">Continua con “{escape(nxt['title'])}”</a>
        </section>''')
    return template('guida', topics=''.join(nav), options=''.join(options), guide='\n'.join(chapters))


def feature_html(page, vod_beta=''):
    slug = page['slug']
    data = FEATURE[slug]
    chapters, content = [], []
    for chapter in page['sections']:
        key, title = chapter['id'], escape(chapter['title'])
        chapters.append(f'<a href="#{key}">{title}</a>')
        picture = ''
        if key in ILLUSTRATIONS:
            preview, image, alt = ILLUSTRATIONS[key]
            caption = 'Beta 12' if preview in ('servizi', 'filtri') else 'Dati di esempio'
            picture = f'''<figure class="inGuide">
              <a class="focusImage" href="assets/{image}" data-preview="{preview}">
                <img src="assets/{image}" alt="{alt}" loading="lazy" width="1920" height="1080"/>
                <i data-icon="expand"></i>
              </a><figcaption>{alt} · {caption}</figcaption></figure>'''
        if key == 'comandi' and slug == 'telecomando':
            picture = template('comandi')
        links = ''.join(f'<a href="{href}" class="more">{label} →</a>' for href,label in CONTEXT_LINKS.get(key, []))
        if links:
            links = f'<div class="links chapterLinks">{links}</div>'
        details = '\n'.join(item_html(s, n == 0) for n,s in enumerate(chapter['items']))
        content.append(f'''<section id="{key}"><h2>{title}</h2><p>{escape(chapter['intro'])}</p>
          {picture}{details}{links}</section>''')
    faq = ''.join(f'<details id="faq-{i}"><summary>{escape(x["q"])}</summary><p>{escape(x["a"])}</p></details>'
                  for i, x in enumerate(page['faq'], 1))
    more = ''.join(f'<a class="more" href="{k}.html">{v["label"]} →</a>' for k,v in FEATURE.items() if k != slug)
    head, _, tail = escape(page['heading']).rpartition(' ')
    first = 'importazione' if slug == 'liste-iptv' else page['sections'][0]['id']
    secondary = '<a class="more" href="#domande">Domande frequenti <i data-icon="right"></i></a>'
    if slug == 'telecomando':
        secondary = '<a class="more" href="index.html#prova-telecomando">Prova il telecomando <i data-icon="right"></i></a>'
    elif slug == 'video-on-demand' and vod_beta:
        secondary = vod_beta
    return template('feature', **data, first=first, heading=f'{head} <em>{tail}</em>',
                    tv_key='info' if slug == 'telecomando' else data['key'], secondary=secondary,
                    lead=escape(page['lead']), chapters='\n'.join(chapters),
                    content='\n'.join(content), faq=faq, related=more)


def canonical(base, slug):
    return base if slug == 'index' else base + slug + '.html'


def metadata(base, slug, meta, current, previous):
    label, title, description = meta
    url = canonical(base, slug)
    image = base + 'assets/lume-tv.jpg'
    app = base + '#app'
    website = base + '#site'
    web = {'@type':'WebSite', '@id':website, 'name':'Lume TV', 'url':base, 'inLanguage':'it-IT'}
    page_type = {'versioni':'CollectionPage', 'progetto':'AboutPage'}.get(slug, 'WebPage')
    page = {'@type':page_type, '@id':url+'#pagina', 'name':title, 'description':description, 'url':url,
            'inLanguage':'it-IT', 'isPartOf':{'@id':website}, 'about':{'@id':app}}
    graph = [web, page]
    if slug == 'index':
        page['mainEntity'] = {'@id':app}
        graph.append({'@type':'SoftwareApplication', '@id':app, 'name':'Lume TV', 'url':base,
            'description':description, 'image':image, 'applicationCategory':'MultimediaApplication',
            'operatingSystem':'Android ' + current['minAndroid'] + ' o successivo', 'inLanguage':'it',
            'softwareVersion':current['version'], 'downloadUrl':current['apk'], 'releaseNotes':current['release'],
            'license':GITHUB + '/blob/main/LICENSE', 'sameAs':GITHUB,
            'screenshot':[base + 'assets/' + f for f in ('catalogo-lume-tv.png','catalogo-lume-telefono.png','tv-vod.webp','mobile-telecomando.png')],
            'offers':{'@type':'Offer','price':0,'priceCurrency':'EUR','url':base+'#download'}})
    else:
        page['breadcrumb'] = {'@type':'BreadcrumbList','itemListElement':[
            {'@type':'ListItem','position':1,'name':'Lume TV','item':base},
            {'@type':'ListItem','position':2,'name':label,'item':url}]}
        if slug in FEATURE:
            page['mainEntity'] = {'@type':'TechArticle','headline':title, 'description':description,
                'image':[base + 'assets/' + FEATURE[slug][key] for key in ('tv','phone')], 'inLanguage':'it-IT',
                'about':{'@id':app}, 'mainEntityOfPage':{'@id':page['@id']},
                'citation':[GITHUB + '/blob/main/docs/GUIDA-' + device + '.md'
                            for device in ('ANDROID-TV','SMARTPHONE-ANDROID')]}
        if slug == 'versioni':
            page['mainEntity'] = {'@type':'ItemList', 'numberOfItems':len(previous),
                'itemListElement':[{'@type':'ListItem','position':i,'name':'Lume TV '+r['version'],
                    'url':r['url']} for i,r in enumerate(previous, 1)]}
    meta = {'description':description, 'robots':'index,follow,max-image-preview:large,max-snippet:-1',
            'theme-color':'#090c11','og:locale':'it_IT','og:type':'article' if slug in FEATURE else 'website',
            'og:site_name':'Lume TV','og:title':title,'og:description':description,'og:url':url,
            'og:image':image,'og:image:width':'1200','og:image:height':'630',
            'og:image:alt':'Lume TV su Android TV e smartphone Android',
            'twitter:card':'summary_large_image','twitter:title':title,'twitter:description':description,
            'twitter:image':image}
    tags = [f'<title>{escape(title)}</title>',f'<link rel="canonical" href="{escape(url)}" />']
    for key,value in meta.items():
        attr = 'property' if key.startswith('og:') else 'name'
        tags.append(f'<meta {attr}="{key}" content="{escape(value)}" />')
    graph_json = js_json({'@context':'https://schema.org','@graph':graph})
    tags.append(f'<script type="application/ld+json">{graph_json}</script>')
    return '\n    '.join(tags)


def discovery(site, base, pages, stable, vod_beta):
    sitemap = ET.Element('urlset', xmlns='http://www.sitemaps.org/schemas/sitemap/0.9')
    description = [
        '# Lume TV', '',
        '> Lume TV è un’app Android gratuita e open source per smartphone, Android TV e Google TV. '
        'L’interfaccia è solo in italiano e la guida integrata copre il palinsesto italiano. '
        'Il Catalogo Lume include dirette gratuite dei canali italiani in chiaro e radio. '
        'La visione dipende dai diritti territoriali e dalle condizioni delle emittenti. '
        'Nella stabile 0.17.0 i video provengono dalle liste personali. '
        'Con Lume TV 0.18.0-beta.12 il catalogo VOD unificato comprende anche i servizi online e funziona senza lista IPTV. '
        'Sulla stessa rete di casa, lo smartphone può fare da telecomando per Lume TV.',
        '', '## Documentazione in italiano', '']
    for slug, (label, _, summary) in pages.items():
        url = canonical(base, slug)
        ET.SubElement(ET.SubElement(sitemap, 'url'), 'loc').text = url
        description.append(f'- [{label}]({url}) — {summary}')
    description += ['', '## Fonti del progetto', '',
        f'- [Versione stabile {stable["version"]}]({stable["release"]}) — APK per Android {stable["minAndroid"]} o successivo.']
    if vod_beta:
        description.append(f'- [Beta 0.18.0-beta.12]({GITHUB}/releases/tag/v0.18.0-beta.12) — Catalogo VOD unificato, JustWatch TV Free, ordinamento e filtri.')
    description += [f'- [Codice sorgente]({GITHUB})', f'- [Manuali ufficiali]({GITHUB}/blob/main/docs/GUIDA-UTENTE.md)', '']
    ET.indent(sitemap)
    ET.ElementTree(sitemap).write(site / 'sitemap.xml', encoding='utf-8', xml_declaration=True)
    (site / 'robots.txt').write_text(f'User-agent: *\nAllow: /\n\nSitemap: {base}sitemap.xml\n', encoding='utf-8')
    (site / 'llms.txt').write_text('\n'.join(description), encoding='utf-8')


def render(site, base):
    base = base.rstrip('/') + '/'
    parts = urlsplit(base)
    if parts.scheme != 'https' or not parts.hostname or parts.query or parts.fragment or parts.username or any(c.isspace() for c in base):
        raise ValueError('LUME_SITE_URL must be an absolute HTTPS site URL')
    latest = script_data(site,'release.js','LUME_RELEASE')
    releases = script_data(site,'versions.js','LUME_VERSIONS')
    previous = [r for r in releases if r['version'] != latest['version']]
    match = [r for r in releases if r['version'] == latest['version']]
    if len(match) != 1 or match[0]['beta'] or match[0]['dev'] or match[0]['apk'] != latest['apk']:
        raise ValueError('Check that the primary download is a published stable version')
    stable = {k:escape(str(v)) for k,v in latest.items()}
    stable['size'] = size_text(latest['size'])
    features = json.loads((TOOLS / 'features.json').read_text(encoding='utf-8'))
    pages = dict(PAGES)
    # A withdrawn beta must not leave a broken archive link or replace the stable APK.
    vod_beta = ''
    if any(r['tag'] == 'v0.18.0-beta.12' and r['beta'] and r.get('apk') for r in previous):
        vod_beta = '<a class="more" href="versioni.html#v0.18.0-beta.12">Scarica la beta 12 <i data-icon="right"></i></a>'
    bodies = {'index':template('index', lists=template('lists'), vod_beta=vod_beta, **stable),
              'progetto':template('progetto'),
              'versioni':template('versioni', rows='\n'.join(map(version_row,previous)), **stable)}
    search = []
    for doc in features:
        slug = doc['slug']
        pages[slug] = (FEATURE[slug]['label'], doc['title'], doc['description'])
        bodies[slug] = feature_html(doc, vod_beta)
        for part in doc['sections']:
            words = [doc['heading'], part['title'], part['intro']]
            words.extend(word for item in part['items'] for word in item.values())
            search.append([slug + '.html#' + part['id'], pages[slug][0], part['title'], ' '.join(words)])
        for i, item in enumerate(doc['faq'], 1):
            search.append([slug + '.html#faq-' + str(i), pages[slug][0], item['q'], item['a']])
    (site/'guide-search.js').write_text('window.LUME_CHAPTERS = '+js_json(search)+';\n', encoding='utf-8')
    bodies['guida'] = manual(pages)
    for slug, info in pages.items():
        classes = {'index':'home','versioni':'archive','guida':'guide','progetto':'project'}
        scripts = {'index':['gallery','home'], 'guida':['guide-search','reader'], 'versioni':['archive'], 'progetto':[]}
        body_class = classes.get(slug, 'feature ' + slug)
        files = ['app'] + scripts.get(slug, ['gallery','feature'])
        script_tags = '\n    '.join(f'<script defer src="{f}.js"></script>' for f in files)
        header = template('header').replace(f'href="{slug}.html">', f'href="{slug}.html" aria-current="page">')
        footer = template('footer')
        if slug == 'index':
            header = header.replace('href="index.html#', 'href="#')
            footer = footer.replace('href="index.html#', 'href="#')
        dialog = template('gallery') if 'gallery' in files else ''
        html = f'''<!doctype html>
<html lang="it" id="inizio">
  <head>
    <meta charset="utf-8" />
    <meta name="viewport" content="width=device-width, initial-scale=1" />
    {metadata(base,slug,info,latest,previous)}
    <link rel="icon" type="image/svg+xml" href="assets/app-icon.svg" />
    <link rel="stylesheet" href="style.css" />
    <noscript><link rel="stylesheet" href="static.css" /></noscript>
    {script_tags}
  </head>
  <body class="{body_class}">
    <!-- Generated from website/tools/templates and the local release metadata. -->
{header}{bodies[slug]}{footer}{dialog}  </body>
</html>
'''
        (site/(slug+'.html')).write_text(html, encoding='utf-8')
    discovery(site, base, pages, latest, bool(vod_beta))


if __name__ == '__main__':
    cli = argparse.ArgumentParser(description=__doc__)
    cli.add_argument('--site', type=Path, default=TOOLS.parent)
    cli.add_argument('--base-url', default=os.environ.get('LUME_SITE_URL') or DEFAULT_BASE)
    args = cli.parse_args()
    render(args.site, args.base_url)

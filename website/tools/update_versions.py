#!/usr/bin/env python3
"""Rebuild the local release archive from GitHub release pages without publishing.

    gh api --method GET --paginate --slurp 'repos/pjor94/LumeTV/releases?per_page=100' > releases.json
    python3 website/tools/update_versions.py releases.json [--check]
"""
import argparse
import json
import re
from datetime import datetime
from pathlib import Path
from zoneinfo import ZoneInfo

SITE = Path(__file__).resolve().parents[1]
OUTPUT = SITE / 'versions.js'
RELEASES = 'https://github.com/pjor94/LumeTV/releases'
ITALY = ZoneInfo('Europe/Rome')

# Short descriptions based on the published release notes. The changelog
# heading supplies the initial text when adding a release with a new tag.
NOTES = {
    '0.18.0-beta.12': 'Cerca film e serie anche senza lista IPTV. JustWatch TV Free è già attivo. Ordina il catalogo e filtra per anno, durata, genere, cast e regia.',
    '0.18.0-beta.8': 'Aggiunge film e puntate in italiano da wedotv e corregge le dirette di K2, Frisbee e Mediaset.',
    '0.18.0-beta.7': 'Scegli più servizi per profilo e scorri il catalogo Video senza cambiare pagina. Lume aggiorna i titoli in background.',
    '0.18.0-beta.6': 'Video riunisce i servizi attivi e le liste in un solo catalogo. Include Nexo TV e la ripresa della visione su Rakuten TV.',
    '0.17.0': 'Ripristina le dirette Mediaset e porta le nuove viste dei canali e la libreria Video nella versione stabile.',
    '0.17.0-beta.7': 'Su Android TV puoi scegliere tra Griglia, Ora e Dopo e Per gruppi. Le opzioni sono divise in sei sezioni.',
    '0.16.0-beta.7': 'Dalla copertina puoi avviare un film, seguire una serie o riprendere la visione su TV e smartphone.',
    '0.15.0-beta.10': 'Corregge il blocco del telecomando sul pulsante Indietro nella schermata Gestisci canali.',
    '0.15.0-beta.9': 'La navigazione sulla TV diventa silenziosa. Puoi riattivare separatamente i suoni delle frecce e del tasto OK.',
    '0.15.0-beta.8': 'Le liste Video occupano meno spazio. Puoi ottimizzare anche quelle già importate.',
    '0.15.0-beta.7': 'Sposti i canali con le frecce sulla TV o trascinandoli sul telefono. Puoi anche annullare l’ultima modifica.',
    '0.15.0-beta.4': 'Puoi scegliere la numerazione dei canali e spostare una diretta indicando la posizione desiderata.',
    '0.15.0-beta.1': 'Le liste personali mostrano i primi canali mentre Lume prepara la guida TV.',
    '0.14.1': 'Introduce il programma beta facoltativo, attivabile separatamente su ogni dispositivo.',
    '0.14.0': 'Introduce i profili Video, le raccolte personalizzate e i filtri per anno, lingua, cast e regia.',
    '0.13.0': 'Puoi scegliere i primi video mentre Lume organizza il resto della lista e prepara la ricerca per categorie.',
    '0.12.1': 'Durante una diretta a schermo intero puoi cambiare canale con le frecce Su e Giù del telecomando.',
    '0.12.0': 'Aggiunge i trailer alle schede dei titoli e permette di passare la visione dal telefono alla TV.',
    '0.11.0': 'Puoi abbinare il telefono alla TV con un codice QR, usarlo come telecomando e creare backup protetti.',
    '0.10.2': 'Corregge un problema che impediva la riproduzione di alcuni canali delle liste personali, tra cui Food Network.',
    '0.10.1': 'Migliora la compatibilità con le liste M3U e il riconoscimento del formato delle dirette.',
    '0.10.0': 'La sezione Video riunisce film, serie, titoli salvati e contenuti da riprendere dalle tue liste.',
    '0.9.0': 'Aggiunge la guida XMLTV personale, il catalogo Video e la possibilità di rivedere programmi dalle sorgenti compatibili.',
    '0.8.0': 'Puoi importare liste M3U da file o indirizzo web. La Home di Android TV può mostrare i canali del catalogo integrato.',
    '0.7.0': 'Introduce il catalogo Radio con ricerca per città, preferiti separati e ascolto a schermo spento sul telefono.',
    '0.6.2': 'Un avviso segnala gli aggiornamenti disponibili quando torni al catalogo, senza interrompere la diretta.',
    '0.6.1': 'Corregge il falso errore di firma durante gli aggiornamenti su Android 9 e 10.',
    '0.6.0': 'Un unico file APK riconosce il dispositivo e offre comandi dedicati al tocco o al telecomando.',
    '0.5.3': 'Il catalogo aggiorna i programmi senza perdere la selezione. Il tasto OK riceve una conferma visiva.',
    '0.5.2': 'Ripristina la riproduzione di La7 e La7 Cinema dopo il passaggio al nuovo sito La7 Play.',
    '0.5.1': 'Aggiunge il pulsante Esci e la conferma di chiusura dalla schermata Canali.',
    '0.5.0': 'La schermata Cosa guardare raccoglie i programmi in onda, in arrivo e della serata, con promemoria locali.',
    '0.4.0': 'La Guida TV mostra il palinsesto delle prossime ore in una griglia con filtri e scorciatoie.',
    '0.3.3': 'Con la freccia sinistra puoi sfogliare i canali senza interrompere la diretta.',
    '0.3.2': 'Aggiunge i loghi dei canali e il controllo automatico degli aggiornamenti dall’app.',
    '0.3.0-dev': 'Introduce il collegamento facoltativo con AURA e il recupero automatico della diretta dopo un’interruzione.',
}


def summary(row):
    """Keep a short plain-text excerpt if the new tag is ahead of the website checkout."""
    paragraph = re.split(r'\n\s*\n', (row.get('body') or '').strip(), maxsplit=1)[0]
    paragraph = re.sub(r'\[([^]]+)]\([^)]+\)', r'\1', paragraph)
    paragraph = re.sub(r'<[^>]+>|[*\x60#]', '', paragraph)
    text = ' '.join(paragraph.strip('- ').split())
    return text if len(text) <= 180 else text[:180].rsplit(' ', 1)[0] + '…'


def describe(row, titles):
    tag = row['tag_name']
    # Match the tag formats accepted by tools/release.py, including future RCs.
    if not re.fullmatch(r'v[0-9]+\.[0-9]+\.[0-9]+(?:-[0-9A-Za-z]+(?:[.-][0-9A-Za-z]+)*)?', tag):
        raise ValueError(f'Check release tag {tag}')
    version = tag[1:]
    beta = version.partition('-')[2].lower().startswith('beta')
    dev = '-' in version and not beta
    if row['prerelease'] != (beta or dev) or row['html_url'] != f'{RELEASES}/tag/{tag}':
        raise ValueError(f'Unexpected release or channel for {tag}')
    assets = {asset['name']: asset for asset in row['assets'] if asset['state'] == 'uploaded'}

    def download(name):
        if name not in assets:
            return None
        url = assets[name]['browser_download_url']
        if url != f'{RELEASES}/download/{tag}/{name}':
            raise ValueError(f'Unexpected asset URL for {tag} {name}')
        return url

    apk_name = f'LumeTV-{version}.apk'
    if any(n.endswith('.apk') and n != apk_name for n in assets):
        raise ValueError(f'Check APK names for {tag}')
    apk = assets.get(apk_name, {})
    digest = apk.get('digest')
    if digest and not re.fullmatch(r'sha256:[a-f0-9]{64}', digest):
        raise ValueError(f'Unexpected APK digest for {tag}')
    date = datetime.fromisoformat(row['published_at'].replace('Z', '+00:00')).astimezone(ITALY)
    return {
        'version': version, 'tag': tag, 'date': date.date().isoformat(),
        'beta': beta, 'dev': dev, 'url': row['html_url'],
        'apk': download(apk_name), 'size': apk.get('size'),
        'sha256': digest.removeprefix('sha256:') if digest else None,
        'source': download(f'LumeTV-{version}-source.zip'), 'checksum': download('SHA256SUMS'),
        'notes': NOTES.get(version) or titles.get(version) or summary(row),
    }


def render(pages, release=None):
    changelog = (SITE.parent / 'CHANGELOG.md').read_text(encoding='utf-8')
    titles = dict(re.findall(r'^## (\S+) · (.+) — \d{4}-\d{2}-\d{2}$', changelog, re.M))
    rows = [r for page in pages for r in page if not r['draft'] and r['published_at']]
    rows.sort(key=lambda r: r['published_at'], reverse=True)
    versions = [describe(row, titles) for row in rows]
    if not versions or len(set(v['tag'] for v in versions)) != len(versions):
        raise ValueError('Empty or duplicate release data')
    if release is None:
        saved = (SITE / 'release.js').read_text(encoding='utf-8')
        release = json.loads(saved.split('window.LUME_RELEASE = ', 1)[-1].strip().removesuffix(';'))
        # Offline regeneration needs a freshly updated release.js.
        current = next((v for v in versions if not v['beta'] and not v['dev']), {})
    else:
        # GitHub can explicitly mark an older publication as latest.
        current = next((v for v in versions if v['version'] == release['version']), {})
    if (current.get('beta') or current.get('dev')
            or any(current.get(key) != release[key] for key in ('version', 'apk', 'size', 'source', 'checksum'))
            or current.get('sha256') not in (None, release['sha256'])):
        raise ValueError('Check that release.js and the latest stable release agree')
    # update.json is authoritative if the GitHub API omitted the digest for this stable APK.
    current['sha256'] = release['sha256']
    return ('// Generated by website/tools/update_versions.py\nwindow.LUME_VERSIONS = '
            + json.dumps(versions, ensure_ascii=False, indent=2) + ';\n')


def main():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument('pages', type=Path, help='Local export from gh api --paginate --slurp')
    parser.add_argument('--check', action='store_true', help='Validate without writing files')
    args = parser.parse_args()
    try:
        content = render(json.loads(args.pages.read_text(encoding='utf-8')))
        if args.check:
            if OUTPUT.read_text(encoding='utf-8') != content:
                raise ValueError('website/versions.js is out of date')
        else:
            OUTPUT.write_text(content, encoding='utf-8')
    except (OSError, KeyError, TypeError, ValueError) as error:
        parser.error(str(error))


if __name__ == '__main__':
    main()

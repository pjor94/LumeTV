# Manutenzione del sito di Lume TV

Il [sito ufficiale di Lume TV](https://pjor94.github.io/LumeTV/) è pubblicato su GitHub Pages. Per l’anteprima locale apri `website/index.html` da disco. Il sito incorpora i dati di rilascio durante la generazione delle pagine. La lettura delle pagine e la ricerca nell’archivio funzionano senza richieste alle API di GitHub. I download richiedono Internet.

## Come si aggiorna il sito

Il workflow [Lume TV website](../../.github/workflows/website.yml) ricostruisce le pagine a partire dal ramo predefinito e dalle versioni pubbliche del progetto. La fase di generazione usa solo richieste GET, controlla i riferimenti locali della documentazione ed esegue i test offline. Nessun passaggio richiede le credenziali di firma Android.

| Variabili di repository | Generazione e verifiche | Pubblica su Pages | Aggiorna il README |
| --- | --- | --- | --- |
| Entrambe assenti o disattivate | Sì | No | No |
| Solo `LUME_PAGES_ENABLED=true` | Sì | Sì | No |
| Solo `LUME_README_ENABLED=true` | Sì | No | Sì, se cambia la stabile |
| Entrambe attive | Sì | Sì | Sì, se cambia la stabile |

Imposta le variabili in **Settings → Secrets and variables → Actions → Variables**. I due job partono dalla stessa generazione verificata e sono indipendenti. Se uno dei due fallisce, l’altro può essere già riuscito. Controlla gli esiti di entrambi prima di ripetere l’esecuzione.

### Quando si aggiorna

- Al termine con esito positivo del workflow [Release](../../.github/workflows/release.yml), `workflow_run` avvia la ricostruzione anche quando la pubblicazione usa il token automatico di GitHub.
- Per le pubblicazioni manuali, l’evento `release` copre le versioni stabili e le anteprime pubblicate, modificate, ritirate o eliminate.
- Le modifiche a `website/` e al workflow su `main` avviano una nuova generazione. In GitHub Actions è disponibile anche l’avvio manuale.
- `build_releases.py` consulta tutte le pagine dell’archivio e la versione che GitHub indica come [ultima stabile](https://github.com/pjor94/LumeTV/releases/latest). Per la stabile controlla il manifesto `update.json`, l’identificativo dell’app, la versione Android minima, i nomi dei file, la dimensione dell’APK e le impronte dichiarate quando disponibili.
- L’ultima stabile alimenta i pulsanti di download. La stabile precedente entra nell’archivio. Una beta o una versione di sviluppo aggiorna l’archivio e lascia il download principale sulla stabile. Le bozze restano escluse. Le schede storiche prive di impronta nei metadati GitHub omettono il valore.
- Per le nuove versioni, il riepilogo usa il titolo della voce nel [changelog](../../CHANGELOG.md) o, in sua assenza, un estratto delle note GitHub. Si può personalizzare il testo nella tabella `NOTES` in `update_versions.py`.
- Dopo il workflow Release viene verificato il tag quando disponibile, insieme alla presenza di una pubblicazione successiva all’avvio del workflow. Se le API tardano a mostrare i dati, il processo riprova dopo 5, 15 e 30 secondi. Una verifica fallita blocca il caricamento del sito e lascia online la copia precedente. Si può ripetere il workflow dopo aver controllato gli allegati.
- Anche per una stabile pubblicata a mano, il processo attende che GitHub aggiorni la versione indicata come ultima. Se hai scelto di lasciare una versione precedente come ultima stabile, avvia il workflow del sito con **Run workflow**. La ricostruzione esplicita usa la scelta di GitHub.

## Aggiornamento automatico del README

Il [riquadro di download](../../README.md#scarica) usa gli stessi dati del sito. `sync_readme.py` controlla la corrispondenza tra stabile e archivio, ricostruisce gli indirizzi ufficiali e aggiorna solo il testo compreso fra `<!-- lume:release:start -->` e `<!-- lume:release:end -->` in `README.md`. Ogni marcatore deve essere presente una volta, da solo sulla propria riga. Mantieni i testi editoriali fuori dal riquadro.

- Il riquadro riporta versione, Android minimo, dimensioni, APK, note, checksum e archivio dei sorgenti. I manuali rimandano allo stesso download tramite `../README.md#scarica`. La versione di riferimento dei manuali e gli screenshot indicano ciò che è stato verificato e si aggiornano dopo un controllo dell’interfaccia.
- Con `LUME_README_ENABLED=true` il job parte dopo Release, per gli eventi di rilascio manuali e con **Run workflow** dal ramo predefinito. Una modifica ai file del sito tramite push esegue la generazione e l’eventuale pubblicazione su Pages, lasciando invariato il README. Con una beta ordinaria il riquadro resta identico e non viene creato alcun commit.
- Solo il job `readme` dispone di `contents: write`. Usa il token temporaneo di GitHub Actions e l’API Contents sul solo `README.md` del ramo predefinito. Invia l’impronta del file letto dal commit verificato per evitare di sovrascrivere modifiche concorrenti. In caso di conflitto ripeti il workflow sul ramo aggiornato. Se il ramo richiede una pull request, conserva la protezione e usa la procedura locale qui sotto su un ramo separato.
- Per sospendere le scritture rimuovi `LUME_README_ENABLED`. Il README conserva l’ultimo aggiornamento riuscito.

## Configurazione di GitHub Pages

In `pjor94/LumeTV` sono attivi sia Pages sia l’aggiornamento del README. Per verificare la configurazione o ripristinarla, usa il workflow sul ramo predefinito `main`.

1. In **Settings → Pages**, verifica che la sorgente sia **GitHub Actions**. L’ambiente `github-pages` accetta il ramo `main` e i tag di versione con lo schema `v[0-9]*.[0-9]*.[0-9]*` per gli eventi di release manuali. Anche in quel caso il workflow genera il sito dai file di `main`.
2. In **Settings → Secrets and variables → Actions → Variables**, controlla le due variabili nella tabella. Non occorre modificare i segreti né le impostazioni di firma Android. Se usi un dominio personalizzato, imposta `LUME_SITE_URL` con l’URL pubblico di base. Il valore predefinito è `https://pjor94.github.io/LumeTV/`.
3. Per rigenerare il sito avvia **Actions → Lume TV website → Run workflow** da `main`. Non occorrono un nuovo tag o una nuova APK.
4. Verifica home, altre sette pagine, galleria, demo, ricerca, archivio, download, `sitemap.xml` e anteprima di condivisione all’indirizzo pubblico. Se cambi dominio, aggiorna i collegamenti nel README fuori dal riquadro automatico e in **About → Website** su GitHub.

Rimuovendo `LUME_PAGES_ENABLED` si sospendono i nuovi caricamenti e le nuove pubblicazioni. Il sito già pubblicato rimane online.

La [documentazione di GitHub sui trigger](https://docs.github.com/en/actions/how-tos/write-workflows/choose-when-workflows-run/trigger-a-workflow) spiega il comportamento di `GITHUB_TOKEN`. Per i permessi di distribuzione vedi la [guida ai workflow Pages](https://docs.github.com/en/pages/getting-started-with-github-pages/using-custom-workflows-with-github-pages).

## Prova locale senza pubblicazione

Esegui i comandi dalla radice del progetto con Python 3.9 o successivo. Scegli una cartella di destinazione nuova o vuota al di fuori di `website/`. Le cartelle sotto `analysis/` sono escluse da Git.

```sh
python3 -m unittest discover -s website/tools -p 'test_*.py'
python3 website/tools/check_docs.py
python3 website/tools/build_releases.py --output analysis/site-preview
python3 website/tools/render.py --site analysis/site-preview
python3 website/tools/check_site.py analysis/site-preview
python3 website/tools/sync_readme.py --site analysis/site-preview --print
```

Per ripetere la generazione con i metadati effettivi di GitHub serve GitHub CLI autenticato. Questo comando scarica i metadati e il manifesto della stabile. Tutti i file risultanti rimangono in locale.

```sh
python3 website/tools/build_releases.py --github --output analysis/site-current
python3 website/tools/render.py --site analysis/site-current
python3 website/tools/check_site.py analysis/site-current
```

Per confrontare il README con la stabile appena verificata usa `python3 website/tools/sync_readme.py --site analysis/site-current --check`. Una differenza produce un esito di errore senza modificare il file. Per aggiornare il riquadro in locale e controllare la modifica esegui i comandi seguenti.

```sh
python3 website/tools/sync_readme.py --site analysis/site-current
python3 website/tools/sync_readme.py --site analysis/site-current --check
python3 website/tools/check_docs.py
git diff -- README.md
```

Per una pull request includi la modifica al README nel ramo proposto. Il workflow non aggiorna i file statici tracciati in `website/`. Dopo una release questi possono ancora contenere la versione precedente. Usa la cartella appena generata dai dati GitHub per evitare di riportare indietro il download.

Per mantenere aggiornate anche le copie offline del progetto, si possono copiare i due file `release.js` e `versions.js` dalla cartella appena verificata in `website/`, poi rigenerare con `python3 website/tools/render.py --site website`. Il workflow usa sempre la propria cartella separata.

### Verificare dati già scaricati

`update_release.py` può verificare il manifesto locale e, se presente nella stessa cartella, anche l’APK. `update_versions.py` può verificare un elenco di pagine già salvato nel formato di `gh api --paginate --slurp`.

```sh
python3 website/tools/update_release.py --check /percorso/update.json
python3 website/tools/update_versions.py --check /percorso/releases.json
```

## Materiali e contenuti

Le schermate del Catalogo Lume in `catalogo-lume-tv.png` e `catalogo-lume-telefono.png` mostrano i canali e i programmi disponibili al momento della cattura della versione 0.17.0, il 28 dicembre 2026. Le dimostrazioni utilizzano anche dati di esempio. Le cinque scene e le tre locandine sono illustrazioni originali create con ImageGen. Il logo e l’icona sono quelli di `docs/brand`. La licenza del font DM Sans si trova in `assets/LICENZA-DM-Sans.txt`.

La galleria comprende 19 schermate TV e 17 smartphone. Le schermate di Servizi e Filtri provengono dalla beta 0.18.0-beta.12 su emulatori Android TV e smartphone del 2 gennaio 2027. I titoli visibili sullo sfondo possono cambiare. Le immagini della guida TV, del programma e dei profili provengono da emulatori con palinsesto e liste di esempio. Le guide usano le catture native in `docs/screenshots/` e condividono altre immagini con `website/assets/`. Non inserire inviti QR attivi, dati personali o credenziali nelle immagini. Verifica anche le didascalie, i riferimenti nel README e i collegamenti della galleria dopo ogni sostituzione.

Le schermate `mobile-telecomando*.png` vengono dall’interfaccia Android di Lume TV 0.17.0 su emulatore, con stato e titoli di esempio. La demo sulla home simula i comandi su immagini locali. I pulsanti aggiornano la TV dimostrativa, mentre le schermate ingrandibili dello smartphone illustrano i comandi disponibili per il programma scelto. La demo non richiede accesso alla rete locale o alla fotocamera.

Aggiorna i modelli in `website/tools/templates/`, gli approfondimenti in `website/tools/features.json` e i testi della guida in `website/tools/guida.json`. Mantieni coerenti gli identificatori degli argomenti e i collegamenti dalle altre pagine. Le descrizioni delle funzioni e le immagini richiedono una verifica editoriale quando cambia l’interfaccia dell’app.

## SEO e ricerca generativa

Le otto pagine sono HTML statico. La ricerca della guida comprende le voci del manuale, i capitoli e le domande frequenti dei quattro approfondimenti. Nel sito esportato, `sitemap.xml` elenca gli indirizzi canonici, `llms.txt` raccoglie i percorsi principali e le fonti, mentre l’immagine di condivisione locale misura 1.200 × 630 pixel. Per le pagine di approfondimento si usano i manuali e i dati verificati della versione indicata. I titoli dimostrativi mostrano come funziona l’app.

- `render.py` aggiorna i dati JSON-LD, i link e l’indice di ricerca. `check_site.py` controlla ogni pagina, i riferimenti interni, gli asset, il collegamento alla versione stabile e le voci d’archivio. Una verifica fallita interrompe il workflow prima della distribuzione.
- I dati su Lume TV descrivono il software gratuito, i sistemi supportati, la versione e le fonti del progetto. Le pagine non espongono valutazioni inventate. La [documentazione di Google sul software](https://developers.google.com/search/docs/appearance/structured-data/software-app) spiega i requisiti aggiuntivi per la visualizzazione avanzata.
- Su [GitHub Pages di progetto](https://docs.github.com/en/pages/getting-started-with-github-pages/what-is-github-pages) il sito è sotto `/LumeTV/`. Il file `robots.txt` generato nella cartella sarà efficace a livello di dominio soltanto se servito alla [radice dell’host](https://developers.google.com/search/docs/crawling-indexing/robots/robots_txt). Una volta pubblicato il progetto conviene verificare l’accesso alle pagine sull’host definitivo e indicare l’indirizzo della sitemap a Search Console. `llms.txt` è un indice facoltativo e non sostituisce le normali pagine.
- L’accessibilità dei contenuti è verificata in locale. L’indicizzazione e le citazioni si misurano dopo la pubblicazione. Vedi le indicazioni di [Google per la ricerca generativa](https://developers.google.com/search/docs/fundamentals/ai-optimization-guide) e di [OpenAI sui crawler di ricerca](https://developers.openai.com/api/docs/bots).

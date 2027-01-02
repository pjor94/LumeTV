<p align="center">
  <a href="https://pjor94.github.io/LumeTV/"><img src="website/assets/lume-tv.jpg" width="100%" alt="Lume TV · La TV, fatta semplice. Apri il sito di Lume TV."></a>
</p>

<p align="center">
  <a href="https://pjor94.github.io/LumeTV/"><b>Sito ufficiale</b></a> ·
  <a href="#scarica"><b>Scarica</b></a> ·
  <a href="docs/GUIDA-ANDROID-TV.md">Android&nbsp;TV e Google&nbsp;TV</a> ·
  <a href="docs/GUIDA-SMARTPHONE-ANDROID.md">Smartphone&nbsp;Android</a> ·
  <a href="#film-serie-e-profili-video">Film e serie</a> ·
  <a href="#telecomando">Telecomando</a> ·
  <a href="CHANGELOG.md">Novità</a> ·
  <a href="#compilazione">Sorgenti</a>
</p>

**Lume TV** è un’app gratuita e open source per smartphone Android, Android TV e Google TV. Con il [Catalogo Lume](https://pjor94.github.io/LumeTV/catalogo-lume.html) puoi guardare i canali italiani in chiaro e ascoltare la radio dal primo avvio, senza account e senza importare liste.

L’interfaccia è disponibile solo in italiano. La guida TV integrata mostra il palinsesto dei canali italiani, quando disponibile.

Con **[Lume TV 0.18.0-beta.14](https://github.com/pjor94/LumeTV/releases/tag/v0.18.0-beta.14)** puoi anche [cercare film e serie in un unico catalogo](#film-serie-e-profili-video). Sei servizi gratuiti sono attivi dal primo avvio, senza account e senza lista personale.

Hai una lista IPTV? Aggiungila da file o da un indirizzo M3U o M3U8. Con il telefono puoi controllare Lume sulla TV, inviare una lista e riprendere un film della tua libreria.

<a id="scarica"></a>

<!-- lume:release:start -->
> [!TIP]
> **[Scarica Lume TV 0.17.0 per Android](https://github.com/pjor94/LumeTV/releases/download/v0.17.0/LumeTV-0.17.0.apk)**
>
> Versione stabile · Android 6.0 o successivo · APK da 4,43 MB
>
> [Note di rilascio](https://github.com/pjor94/LumeTV/releases/tag/v0.17.0) · [Checksum SHA-256](https://github.com/pjor94/LumeTV/releases/download/v0.17.0/SHA256SUMS) · [Sorgenti ZIP](https://github.com/pjor94/LumeTV/releases/download/v0.17.0/LumeTV-0.17.0-source.zip)
<!-- lume:release:end -->

**Vuoi provare il catalogo VOD unificato?** [Scarica l’APK beta 14](https://github.com/pjor94/LumeTV/releases/download/v0.18.0-beta.14/LumeTV-0.18.0-beta.14.apk) oppure attiva [Partecipa al programma beta](#programma-beta) sul dispositivo. [Note e checksum della beta](https://github.com/pjor94/LumeTV/releases/tag/v0.18.0-beta.14).

[Come installare l’APK](#distribuzione-e-installazione) · [Versioni precedenti e beta](https://pjor94.github.io/LumeTV/versioni.html) · [Cerca nella guida](https://pjor94.github.io/LumeTV/guida.html) · [Manuali](docs/GUIDA-UTENTE.md)

**Ti è utile Lume TV?** Premi **⭐ Star** in alto su GitHub per ritrovare il progetto oppure condividi il [sito ufficiale](https://pjor94.github.io/LumeTV/) con un amico.

## Grazie a WorldLiveTV

**Il Catalogo Lume esiste grazie a [WorldLiveTV](https://github.com/WorldLiveTV/WorldLiveTV.github.io) e a WLTV Group.** Il catalogo delle sorgenti e le integrazioni delle emittenti derivano dal loro add-on per Kodi, `plugin.video.wltvhelper`. Lume TV adatta la logica di risoluzione in Kotlin e usa AndroidX Media3 per la riproduzione. Il merito della raccolta e della manutenzione delle sorgenti resta al progetto originale e ai suoi collaboratori.

Lume TV è un progetto indipendente, distribuito con licenza **GPL-3.0-or-later**. Non è un’app ufficiale di WorldLiveTV né delle emittenti. Consulta [crediti, versioni di riferimento e file adattati](THIRD_PARTY_NOTICES.md).

<a id="canali-e-opzioni"></a>
<a id="funzioni"></a>
<a id="tv-radio-e-riproduzione-continua"></a>

## Catalogo Lume, dirette e radio

<p align="center">
  <img src="docs/screenshots/catalog.png" width="77%" alt="Catalogo Lume su TV, con griglia dei canali e programma in onda">
  <img src="docs/screenshots/smartphone/catalog.png" width="19%" alt="Canali del Catalogo Lume sul telefono con ricerca e filtri">
</p>

- Apri **Canali** o **Radio**. Puoi cercare un’emittente, scegliere un gruppo e ordinare i preferiti. Sulla TV scegli tra **Griglia**, **Ora e Dopo** e **Per gruppi**.
- Durante la diretta premi **Sinistra** sulla TV oppure tocca il video e poi **Canali** sul telefono. La scelta tra **Tutti**, **Preferiti** e, se presente, il gruppo di partenza cambia anche lo zapping per quella sorgente. Sul telefono vedi il nome del gruppo.
- Per tornare all’ultima diretta scegli **Precedente** sulla TV o **Torna a** sul telefono. Per scorrere tutte le emittenti apri **Opzioni → Canali → CH+/CH− → Tutti i canali** sulla TV oppure **Opzioni → Cambio canale → Tutte le emittenti** sul telefono.
- Sul telefono puoi continuare ad ascoltare la radio in sottofondo e guardare la TV in una finestra mobile sui dispositivi compatibili.

[Viste e comandi TV](docs/CANALI-0.15.0.md) · [Preferiti e cambio canale](docs/GUIDA-ANDROID-TV.md#preferiti-e-cambio-canale) · [Radio e multitasking](docs/GUIDA-SMARTPHONE-ANDROID.md#radio-e-multitasking)

<a id="la-nuova-guida-tv"></a>

## Guida TV e palinsesto

<p align="center">
  <img src="docs/screenshots/guide.png" width="77%" alt="Guida TV con orari, canali e programmi successivi">
  <img src="docs/screenshots/smartphone/programme.png" width="19%" alt="Scheda del programma I sentieri del vento sul telefono con avviso impostato">
</p>

Apri **Guida TV** sul televisore o **Guida** sul telefono per confrontare gli orari. Se cerchi un’idea, prova **Cosa guardare** sulla TV o **Scopri** sul telefono. Per impostare un avviso, seleziona un programma futuro in **Cosa guardare** sulla TV oppure aprine la scheda sul telefono. Con Lume aperta, il promemoria appare circa due minuti prima dell’inizio.

[Leggere la guida sulla TV](docs/GUIDA-ANDROID-TV.md#consultare-la-guida-tv) · [Impostare un avviso sul telefono](docs/GUIDA-SMARTPHONE-ANDROID.md#impostare-un-avviso)

## Importare una lista IPTV

1. Sulla TV apri **Opzioni → Liste e spazio → Le mie liste**. Sul telefono apri **Opzioni → Le mie liste**.
2. Aggiungi l’indirizzo o scegli un file M3U o M3U8 che sei autorizzato a usare. Puoi indicare una guida XMLTV e configurare l’archivio dei programmi se la sorgente lo supporta.
3. Con **Verifica lista** controlla esempi, duplicati e voci escluse. **Interrompi verifica** conserva i campi compilati. Premi **Importa lista** per salvare.

[Configurazione su TV](docs/GUIDA-ANDROID-TV.md#liste-personali) · [Configurazione su smartphone](docs/GUIDA-SMARTPHONE-ANDROID.md#liste-personali) · [Formati, limiti e accesso](docs/personal-playlists.md)

## Film, serie e profili Video

### Video nella beta 14

In **Video** usi la stessa schermata con le sole liste personali, con i servizi online o con entrambi. Da **Servizi → Scegli liste** seleziona le singole liste, conferma con **Usa selezione** e poi **Mostra risultati**. Per importare o modificare una lista continua a usare [Le mie liste nelle Opzioni](#importare-una-lista-iptv).

- In **Tutti** il carosello propone titoli delle fonti selezionate. Le liste grandi possono contribuire con più proposte.
- **Ordina** e **Filtri** sono accessibili anche in **Continua a guardare**. **Categorie** apre i gruppi delle liste selezionate.
- Da **Raccolte** puoi salvare una ricerca, personalizzare le righe della pagina iniziale e recuperare i titoli personali nascosti. **Profili** è sempre nella testata di Video.

[Guida alla beta 14](docs/GUIDA-UTENTE.md#video-nella-beta-14) · [Comandi TV](docs/GUIDA-ANDROID-TV.md#video-nella-beta-14) · [Comandi touch](docs/GUIDA-SMARTPHONE-ANDROID.md#video-nella-beta-14)

### Catalogo VOD unificato nella beta 14

Apri **Video** da un profilo adulto. Puoi scegliere un film o una serie anche senza importare una lista. Se ne hai già una, vedrai i suoi titoli accanto a quelli dei servizi selezionati. Scorri con il telecomando o con il dito per caricare le righe successive.

<p align="center">
  <img src="website/assets/tv-servizi.png" width="77%" alt="Seleziona servizi su Android TV con le sei fonti gratuite attive nella beta 12">
  <img src="website/assets/mobile-filtri.png" width="19%" alt="Filtri per anno di uscita, durata, genere, cast e regia sul telefono">
</p>

| Cosa vuoi vedere | Come iniziare |
| --- | --- |
| **Pluto TV**, **La7Play**, **Nexo TV** e la selezione gratuita di **Rakuten TV** | Sono già attivi senza account. Su Rakuten TV il lettore usa una sessione ospite. |
| **wedotv** e **JustWatch TV Free** | Sono già attivi senza account. Lume seleziona i film e le puntate per cui il servizio indica l’audio italiano. Alcuni film di wedotv sono disponibili solo di notte. |
| **RaiPlay** e **Mediaset Infinity** | In **Video → Servizi → Gestisci servizi e accessi** collega il tuo account gratuito. |
| **Le mie liste** | In **Video → Servizi** aggiungile alla selezione oppure scegli solo questa voce per limitare il catalogo ai tuoi video. |

**Hai 90 minuti per un film?**

1. Apri **Video → Servizi**, spunta le fonti che ti interessano e scegli **Mostra risultati**. Con **Tutte le fonti disponibili** includi anche quelli che attiverai in seguito. Se avevi disattivato JustWatch, puoi riattivarlo da **Gestisci servizi e accessi**.
2. In **Film → Filtri** scegli **Durata → Entro 90 minuti** e aggiungi un genere. Premi **Mostra risultati**. Puoi anche combinare anno, intervallo o decennio con **Cast e regia**.
3. Scegli **Ordina → Anno · più recenti**. Puoi ordinare per titolo, anno o durata in entrambe le direzioni. Lume considera l’intera selezione e ricorda l’ordine per sezione e profilo. Con **Senza anno** e **Senza durata** trovi i titoli privi di quei dati.
4. Apri una scheda e scegli **Guarda**. Se Lume riconosce più edizioni dello stesso titolo, puoi scegliere dove guardarlo con **Fonti** su TV o **Cambia fonte** sul telefono. Per una serie apri **Stagioni ed episodi** e seleziona la puntata.

La riproduzione avviene nel lettore di Lume. La disponibilità dipende dal territorio, dal servizio e dal dispositivo. I servizi gratuiti possono mostrare pubblicità. Rakuten TV e JustWatch TV Free richiedono Widevine e una licenza valida per il titolo scelto.

**Cerca** consulta sul dispositivo i titoli delle fonti selezionate, anche quelli che non hai ancora raggiunto scorrendo. Lume aggiorna tutti i servizi attivi, anche se li hai esclusi dal filtro. Su reti senza limiti di consumo chiede ad Android un controllo ogni sei ore. Aprire **Video** o scegliere **↻** può usare anche i dati mobili.

I filtri usano le informazioni delle fonti e le schede TMDB già associate. Se attivi le [informazioni online](docs/tmdb.md), Lume cerca nuovi dati su TMDB solo quando apri una scheda e ne ha bisogno. Puoi trovare anche trama, cast e trailer.

### Preferiti, ripresa e profili

In **Video** trovi anche **Documentari** e **Aggiunti di recente** dove disponibili. Ogni profilo adulto conserva i propri **Preferiti** e la selezione dei servizi. **Continua a guardare** riprende i titoli delle tue liste e di Rakuten TV. Attivare o disattivare un servizio senza account vale per tutti i profili adulti del dispositivo. I profili bambini accedono solo alle categorie consentite delle liste personali.

Puoi creare fino a dieci profili, incluso **Principale**. Nella beta 14 apri **Video → Profili**. La beta non include **Rivedi la TV**.

### Liste personali nella stabile 0.17.0

Nella versione stabile **Video** compare quando Lume riconosce film o episodi in una lista attiva. Se mancano dei titoli, controlla **Lettura e contenuti → Riconoscimento VOD** nelle impostazioni della lista. Puoi cercare un episodio, salvare una raccolta e riprendere la visione.

[Guida al catalogo VOD](https://pjor94.github.io/LumeTV/video-on-demand.html#catalogo-unificato) · [Video su TV](docs/GUIDA-ANDROID-TV.md#catalogo-online) · [Video sul telefono](docs/GUIDA-SMARTPHONE-ANDROID.md#catalogo-online) · [Profili e sincronizzazione](docs/PROFILI-VIDEO.md) · [TMDB e trailer](docs/tmdb.md)

<a id="telecomando"></a>
<a id="telecomando-su-android-tv"></a>

## Usare il telefono come telecomando

<p align="center">
  <img src="website/assets/tv-info.webp" width="77%" alt="Diretta sulla TV con le informazioni del programma Oltre le vette">
  <img src="website/assets/mobile-telecomando.png" width="19%" alt="Telecomando sul telefono collegato alla TV del soggiorno con frecce, pausa e cambio canale">
</p>

1. Collega i dispositivi alla stessa rete locale e apri Lume su entrambi.
2. Sulla TV apri **Opzioni → Collegamenti → Collega telefono**. Sul telefono tocca **Telecomando** e inquadra il QR. La scansione autorizza subito il telefono. Se scegli **Altri metodi**, inserisci i dati mostrati e conferma **Consenti** con il telecomando fisico.
3. Usa le frecce, **OK** e **Indietro** per navigare. Durante la visione puoi cambiare canale, mettere in pausa e scegliere le tracce disponibili.

| Cosa vuoi fare | Come procedere |
| --- | --- |
| [Inviare una lista](docs/GUIDA-SMARTPHONE-ANDROID.md#inviare-una-lista-alla-tv) | Apri **Telecomando → Invia lista alla TV**. Verifica la destinazione e conferma **Importa sulla TV**. La TV riceve una copia con le impostazioni di accesso e della guida. Le liste già presenti restano separate. |
| [Passare dal telefono alla TV](docs/GUIDA-SMARTPHONE-ANDROID.md#guardare-sulla-tv) | Tocca **Guarda sulla TV**. Il televisore cerca lo stesso contenuto nel proprio catalogo e, per un video, riprende dalla posizione inviata. Per i contenuti personali attiva la stessa lista sui due dispositivi. Per i servizi online della beta apri il titolo direttamente sulla TV. |
| [Sincronizzare due profili adulti](docs/PROFILI-VIDEO.md) | Sulla TV apri [Profili](docs/PROFILI-VIDEO.md) in **Video** e seleziona **Sincronizza con il telefono**. Autorizza lo scambio e avvialo dal telefono entro cinque minuti. L’operazione è manuale e riguarda i profili attivi. |

[Abbinamento e revoca](docs/GUIDA-ANDROID-TV.md#collega-telefono) · [Comandi fisici su TV](docs/GUIDA-ANDROID-TV.md#telecomando-riferimento-rapido) · [Telecomando sul telefono](docs/GUIDA-SMARTPHONE-ANDROID.md#telecomando-e-collegamento-tv)

*Le immagini del Catalogo Lume mostrano le emittenti e il palinsesto al momento della cattura. Le altre schermate usano programmi, titoli e dispositivi di esempio.*

<a id="android-tv-e-smartphone-android"></a>
<a id="smartphone-android--in-sviluppo"></a>

## Distribuzione e installazione

Un’unica APK firmata riconosce il dispositivo. In modalità automatica i telefoni usano i comandi touch, mentre Android TV, Google TV e tablet usano quelli per telecomando. Puoi [scegliere l’interfaccia](docs/GUIDA-UTENTE.md#quale-interfaccia-si-apre) nelle Opzioni.

1. [Scarica l’APK stabile](#scarica) dal progetto. Nella [pagina delle release](https://github.com/pjor94/LumeTV/releases) trovi anche i sorgenti completi, i checksum SHA-256 e l’impronta del certificato delle versioni recenti.
2. Apri il file sul telefono o trasferiscilo sulla TV e aprilo con un gestore file.
3. Se Android lo richiede, autorizza l’installazione per l’app che ha aperto il file. Conferma e avvia Lume.

### Aggiornamenti dall’app

Apri **Opzioni → App e aggiornamenti → Aggiornamenti** sulla TV oppure **Opzioni → Aggiornamenti** sul telefono. Scegli **Controlla ora**, poi **Scarica e aggiorna**. Lume verifica il file e la firma prima di aprire il programma di installazione Android. Conferma sul dispositivo.

Con i controlli automatici attivi, Lume cerca aggiornamenti all’avvio e durante l’uso a intervalli di almeno 30 minuti. Durante una diretta l’avviso attende il ritorno al catalogo. Con **Più tardi** lo rimandi al prossimo avvio.

### Programma beta

Attiva **Partecipa al programma beta** in **Aggiornamenti** sul dispositivo interessato. Se disattivi la partecipazione, mantieni la versione installata finché diventa disponibile una stabile compatibile con un codice di versione superiore.

<a id="novità-della-0170"></a>
<a id="novità-della-0140"></a>
<a id="novità-della-0130"></a>
<a id="novità-della-0121"></a>
<a id="novità-della-0120"></a>

### Novità e versioni precedenti

Consulta il [changelog delle versioni stabili](CHANGELOG.md) e le [novità della beta 14](https://github.com/pjor94/LumeTV/releases/tag/v0.18.0-beta.14). Per recuperare un’APK precedente apri [tutte le release](https://github.com/pjor94/LumeTV/releases) e scegli il numero che ti serve. Le versioni di prova sono contrassegnate come *Pre-release*. Android può impedire il ritorno a una versione con codice inferiore.

<details>
<summary>Installazione con ADB, firme e dispositivi con vecchie versioni</summary>

Con ADB autorizzato usa `adb install -r LumeTV-VERSIONE.apk`, sostituendo `VERSIONE` con il numero scaricato. Android conserva i dati quando aggiorni con la stessa firma. Il passaggio da una build di sviluppo o firmata con una chiave diversa può richiedere la disinstallazione, con perdita dei dati locali. Prima di procedere crea un backup.

L’interfaccia touch è disponibile dalla 0.6.0. Su Android 9 e 10, fino alla 0.6.0, l’aggiornatore può riportare un falso errore di firma. Installa manualmente l’APK ufficiale compatibile sopra la versione esistente. Codec e DRM possono comportarsi diversamente a seconda del dispositivo.

</details>

<a id="video-e-spazio-sul-dispositivo"></a>

## Backup e spazio

Apri **Opzioni → Liste e spazio → Backup e ripristino** sulla TV o **Opzioni → Backup e ripristino** sul telefono. Conserva la password del file `.lumebackup`. Per Video, il backup della cronologia e dei preferiti riguarda il profilo **Principale**. Puoi esaminare i dati prima del ripristino e scegliere cosa recuperare.

[Backup su TV](docs/GUIDA-ANDROID-TV.md#backup-e-ripristino) · [Backup sul telefono](docs/GUIDA-SMARTPHONE-ANDROID.md#backup-e-ripristino) · [Gestire lo spazio](docs/SPAZIO-0.15.0.md)

<details>
<summary>Come si aggiornano il catalogo, i loghi e il palinsesto</summary>

## Catalogo e guida

Il catalogo viene aggiornato ogni 24 ore mentre usi l’app. La lista inclusa nell’APK serve per il primo avvio. Nomi, numerazioni e nuovi canali delle integrazioni supportate arrivano direttamente dal servizio WLTV.

RSI La1 e RSI La2 sono escluse dal catalogo incluso, dalla sua cache e dai suoi aggiornamenti, anche quando presenti nella sorgente integrata. Alle liste personali questo filtro non si applica. Le due emittenti seguono le normali regole di importazione e riproduzione della lista.

La guida usa il servizio [EPG-Guide](https://epg-guide.com/) e si aggiorna ogni sei ore. Per le liste personali senza guida propria, [EPGShare IT1](https://epgshare01.online/) completa i metadati ancora mancanti dopo Lume, con aggiornamenti ogni quattro ore e cache separata. Non tutti i canali hanno un palinsesto disponibile. In caso di errore o di pausa richiesta dal servizio, Lume conserva i programmi già scaricati e riprova in seguito.

I loghi del catalogo, della guida e del pannello della diretta vengono scaricati direttamente dagli indirizzi della playlist e della guida, poi conservati sul dispositivo. Le immagini salvate vengono ricontrollate dopo sette giorni e rimangono disponibili quando la sorgente non risponde. Le edizioni TGR possono condividere il marchio Rai 3, mantenendo separati i programmi regionali. Quando manca un logo, il suo spazio resta vuoto e il nome del canale rimane visibile, mantenendo gli allineamenti delle schede. Alcune sorgenti di immagini usano HTTP. Le eccezioni sono limitate alle destinazioni previste e il download controlla anche i redirect.

Il pulsante ↻ permette di richiedere un aggiornamento. Le modifiche alle API delle emittenti possono invece richiedere una nuova versione dell’app.

</details>

## Compilazione

Servono JDK 17 e Android SDK 36. Configura l’SDK in Android Studio o nel file locale `local.properties`. Per eseguire i test, i controlli Lint e la compilazione di sviluppo usa il wrapper del progetto.

```sh
./gradlew :core:test :app:testDebugUnitTest :app:lintDebug :app:assembleDebug
```

Per installare la build su un dispositivo collegato e autorizzato con ADB esegui `adb install -r app/build/outputs/apk/debug/app-debug.apk`.

- [Contribuire e collaudare l’app](CONTRIBUTING.md)
- [Preparare una release e i sorgenti corrispondenti](docs/RELEASE.md)
- [Aggiornare il sito e il download nel README](website/tools/README.md)
- [Integrare Lume nella Home della TV](docs/integration-launchers.md) e [collegare AURA](docs/integration-aura.md)

## Privacy

Lume TV non richiede un account e non contiene telemetria. Il dispositivo conserva catalogo, guida, liste, preferiti, cronologia e impostazioni. Le sessioni anonime delle dirette Mediaset restano in memoria.

- **Catalogo e dirette.** L’app contatta i servizi di WLTV, EPG-Guide, EPGShare01, delle emittenti e delle sorgenti che configuri. Il controllo aggiornamenti e il download delle APK contattano GitHub. Puoi disattivare il controllo automatico in **Aggiornamenti**.
- **Informazioni sui video.** Se la funzione è disponibile e attiva, Lume può inviare a TMDB titolo, tipo, anno, identificativi pubblici o il testo della ricerca manuale. Vale per le liste personali e, nella beta 0.18.0-beta.14, anche per i servizi online. Lume contatta YouTube per riprodurre un trailer quando lo scegli. Le richieste escludono URL dei flussi, credenziali e cookie delle fonti. Gestisci le [informazioni online](docs/tmdb.md) da **Opzioni → Video → Informazioni sui video** sulla TV o **Opzioni → Informazioni sui video** sul telefono.
- **Catalogo online nella beta.** Lume richiede il catalogo a tutti i servizi attivi e li contatta per le immagini e la riproduzione. Il filtro del profilo, le impostazioni delle fonti senza account e i preferiti online restano sul dispositivo.
- **Catalogo locale.** Lume salva sul dispositivo titoli, descrizioni, generi, identificativi pubblici, riferimenti alle immagini e scadenze disponibili. Nella griglia **Cerca** consulta questo indice senza inviare il testo della ricerca ai servizi. L’indice è escluso dai backup e non contiene credenziali, sessioni o indirizzi di riproduzione.
- **JustWatch TV Free nella beta.** Il servizio è attivo per impostazione predefinita. Finché resta attivo, Lume richiede le schede e le immagini del catalogo. La ricerca rimane sul dispositivo. Quando chiedi di guardare un titolo, Lume comunica al servizio l’offerta scelta e il tipo di dispositivo. Gli indirizzi temporanei del video e della licenza non vengono salvati nell’indice.
- **Nexo TV e wedotv nella beta.** Lume contatta i servizi e i loro fornitori per il catalogo, le immagini e la riproduzione. La ricerca avviene sul dispositivo. Lume non invia telemetria di visione e non integra SDK pubblicitari per questi servizi. Il lettore riproduce il flusso ricevuto, compresi eventuali spot inseriti dal fornitore.
- **Rakuten TV nella beta.** Le posizioni di visione restano sul dispositivo per ciascun profilo adulto. Puoi cancellarle da **Servizi → Gestisci servizi e accessi → Rakuten TV**. Se attivi **Guarda successivo su Android TV**, i titoli possono comparire nella Home condivisa della TV.
- **Accesso ai servizi video.** Lume invia email e password direttamente a RaiPlay, senza salvarle. Per Mediaset Infinity confermi il collegamento su un altro dispositivo tramite codice o QR. Le sessioni restano solo in memoria per il profilo attivo. Terminano quando scegli **Esci e disattiva**, cambi profilo, il processo di Lume si chiude o l’accesso scade.
- **Telefono e TV.** L’abbinamento e lo scambio dei dati avvengono sulla rete locale. Mostra il QR solo a chi vuoi autorizzare. Prima di inviare una lista controlla il nome della TV, perché riceverà anche le impostazioni di accesso e della guida. La sincronizzazione dei profili Video esclude le credenziali, i PIN e le liste.

## Sorgenti e diritti

Lume TV è un client indipendente per la riproduzione di dirette televisive, radio e contenuti on demand dalle liste personali e, nella beta, dai servizi online. Il catalogo e parte della logica delle integrazioni derivano dal progetto WorldLiveTV, come documentato nelle attribuzioni.

L’app contatta endpoint esposti su Internet dai servizi sorgente e riproduce i flussi direttamente sul dispositivo, senza ospitare o ritrasmettere le trasmissioni attraverso server del progetto. Alcune integrazioni richiedono sessioni anonime, token temporanei o il normale processo DRM previsto dal fornitore. La raggiungibilità tecnica di un endpoint **non costituisce un’autorizzazione** a utilizzarlo o a distribuirne i contenuti tramite un client di terzi. Non garantiamo che tutti gli endpoint siano sempre accessibili o utilizzabili in ogni territorio.

Disponibilità e accesso dipendono dai fornitori, dai diritti territoriali e dalle condizioni applicabili. Gli utenti devono rispettare tali condizioni e utilizzare il software nei limiti dei diritti di cui dispongono. Il progetto non concede diritti su trasmissioni, palinsesti, marchi o loghi delle emittenti e non è affiliato alle emittenti né a WorldLiveTV.

### Garanzie e responsabilità

Il software è fornito «così com’è», senza garanzie, nella misura consentita dalla legge e secondo le sezioni 15–17 della GNU GPL. Nella stessa misura, autori e contributori escludono la responsabilità per danni derivanti dall’uso del software. Questa dichiarazione non esclude responsabilità inderogabili, non autorizza utilizzi illeciti e non impedisce ai titolari dei diritti di farli valere. Non costituisce un esonero assoluto da ogni responsabilità.

### Segnalazioni e richieste di rimozione

Per chiedere la rimozione di un canale o segnalare un problema relativo ai diritti, [apri una issue nel repository](https://github.com/pjor94/LumeTV/issues/new?template=rights.yml). Indica il canale, la sorgente interessata, il motivo della richiesta e, se agisci per un titolare, elementi utili a verificarne la titolarità o la delega. Non pubblicare credenziali, token o dati personali riservati nelle issue pubbliche.

Le segnalazioni saranno esaminate e, quando necessario, il canale o l’integrazione saranno rimossi o disabilitati, adottando misure per impedirne la reintroduzione dagli aggiornamenti. La rimozione può richiedere una nuova versione dell’app e non modifica copie già scaricate. Non è necessario avviare una contestazione formale su GitHub per contattare il progetto.

## Licenza

Il codice e le risorse originali di Lume TV sono distribuiti sotto [GNU GPL versione 3 o successiva](LICENSE). Le integrazioni derivate da WorldLiveTV mantengono la stessa licenza. Crediti, avvisi di modifica e licenze delle dipendenze sono in [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md) e nell’app. Sulla TV apri **Opzioni → App e aggiornamenti → Licenze e avvisi**. Sul telefono apri **Opzioni → Licenze e avvisi**. Gli archivi sorgente completi comprendono anche le dipendenze descritte in [third_party/README.md](third_party/README.md). Chi ridistribuisce una propria APK deve rispettare gli obblighi di disponibilità dei sorgenti previsti dalle licenze applicabili. Nomi, loghi e trasmissioni delle emittenti appartengono ai rispettivi titolari.

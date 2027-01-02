# Guida Lume TV per smartphone Android

Questa guida descrive i comandi touch di **Lume TV 0.17.0** nella versione stabile. La stessa APK include anche l’[interfaccia per telecomando](GUIDA-ANDROID-TV.md). Consulta [installazione e primo avvio](#installazione-e-primo-avvio) per iniziare con il **Catalogo Lume**.

Per guardare film e serie **anche senza una lista personale**, scarica la [beta 0.18.0-beta.14](https://github.com/pjor94/LumeTV/releases/tag/v0.18.0-beta.14) e segui i passaggi del [catalogo unificato](#catalogo-online). Se hai già Lume, in **Opzioni → Aggiornamenti** attiva **Partecipa al programma beta** e scegli **Controlla ora** per cercare l’ultima anteprima.

**Canali nella Home** compare nelle Opzioni soltanto sui dispositivi TV, anche quando si usa l’interfaccia Smartphone.

[Tutte le guide](GUIDA-UTENTE.md) · [Torna al progetto](../README.md) · [Novità](../CHANGELOG.md)

Le schermate provengono dall’app nativa su emulatore Android. Il Catalogo Lume mostra canali e palinsesto reali al momento dell’acquisizione. Gli esempi di guida, riproduzione, liste personali e telecomando usano dati dimostrativi.

## In questa guida

- [Telecomando e collegamento TV](#telecomando-e-collegamento-tv)
  - [Collegare con il QR](#collegare-con-il-qr)
  - [Collegare senza fotocamera](#collegare-senza-fotocamera)
  - [Controllare la TV dal telefono](#controllare-la-tv-dal-telefono)
  - [Inviare una lista alla TV](#inviare-una-lista-alla-tv)
  - [Guardare sulla TV](#guardare-sulla-tv)
- [Liste personali](#liste-personali)
  - [Guida e archivio](#guida-e-archivio)
- [Video on demand](#video-on-demand)
  - [Video nella beta 14](#video-nella-beta-14)
  - [Catalogo online](#catalogo-online)
  - [Se Video non compare](#se-video-non-compare)
  - [Trame, locandine e trailer](#trame-locandine-e-trailer)
- [Backup e ripristino](#backup-e-ripristino)
- [Installazione e primo avvio](#installazione-e-primo-avvio)
- [Scegliere l’interfaccia](#scegliere-linterfaccia)
- [Navigare tra le sezioni](#navigare-tra-le-sezioni)
- [Cercare e guardare un canale](#cercare-e-guardare-un-canale)
  - [Ordinare i canali](#ordinare-i-canali)
- [Salvare i preferiti](#salvare-i-preferiti)
- [Consultare la Guida](#consultare-la-guida)
- [Scoprire cosa guardare](#scoprire-cosa-guardare)
- [Impostare un avviso](#impostare-un-avviso)
- [Usare i controlli della diretta](#usare-i-controlli-della-diretta)
- [Cambiare canale durante la visione](#cambiare-canale-durante-la-visione)
- [Aggiornare catalogo, guida e applicazione](#aggiornare-catalogo-guida-e-applicazione)
- [Tornare indietro e uscire](#tornare-indietro-e-uscire)
- [Se qualcosa non funziona](#se-qualcosa-non-funziona)
- [Dati e collegamento con AURA](#dati-e-collegamento-con-aura)
- [Radio e multitasking](#radio-e-multitasking)
  - [Opzioni riproduzione e timer](#opzioni-riproduzione-e-timer)

<a id="telecomando-e-collegamento-tv-in-sviluppo"></a>

## Telecomando e collegamento TV

Per usare il telefono come telecomando serve **Lume TV 0.11.0 o successiva** su entrambi i dispositivi. Apri Lume sulla TV e collega i dispositivi alla stessa rete privata IPv4. La TV può essere collegata con un cavo Ethernet. Le reti ospiti che isolano i dispositivi possono impedire il collegamento anche con il QR.

### Collegare con il QR

1. Sulla TV apri **Opzioni → Collegamenti → Collega telefono**. Lascia aperta la schermata con il QR.
2. Sul telefono apri Lume e tocca **Telecomando** in alto oppure **Opzioni → Telecomando**. Consenti l’uso della fotocamera e inquadra il QR mostrato sulla TV.
3. Il telecomando si apre sul telefono e la TV torna alla schermata precedente, mantenendo lo stato della riproduzione.

**Chi inquadra il QR può controllare Lume sulla TV.** Il codice è monouso e si rinnova ogni due minuti finché la schermata resta aperta. Per il collegamento usa il QR generato dalla TV, diverso da quello per scaricare l’app.

Ai successivi accessi **Telecomando** riconnette l’ultima TV usata. Tocca il nome della TV nell’intestazione per cambiarla, scansionare un altro QR o rimuovere un collegamento salvato tenendo premuto il nome nell’elenco. Se annulli la scansione, puoi riprovare dalla stessa pagina.

### Collegare senza fotocamera

1. Sulla TV apri **Collega telefono → Altri metodi**. Tieni a portata di mano il telecomando fisico.
2. Sul telefono scegli **Telecomando → Altri metodi** e seleziona la TV rilevata. Se manca dall’elenco, usa **Inserisci indirizzo** e riporta l’IP e la porta mostrati sulla TV.
3. Inserisci il codice di 16 caratteri, tocca **Collega** e conferma **Consenti** sulla TV con il telecomando fisico.

Se passi dal QR al codice manuale o viceversa, l’invito precedente scade.

### Controllare la TV dal telefono

Il nome della TV in alto indica quale dispositivo controlli. La croce direzionale con **OK** al centro sposta la selezione e apre la voce evidenziata sul televisore anche senza una riproduzione attiva.

- **Indietro** nella pulsantiera torna alla schermata precedente sulla TV. La freccia in alto sul telefono chiude il telecomando.
- **Home** apre il catalogo di Lume e **Opzioni** apre le impostazioni sul televisore. Se sulla TV è aperta una finestra di scelta, chiudila prima usando le frecce, **OK** o **Indietro**.
- Nelle dirette usa **CH − / CH +** per cambiare canale. Per un video scegli **−10 s / +30 s** per spostarti nella riproduzione. Puoi usare **Pausa / Riprendi** in entrambi i casi.
- Quando disponibili, usa **Prossimo episodio** per passare alla puntata seguente o **Torna alla diretta** per uscire dall’archivio. Se il video permette di cercare una scena, trascina il cursore sulla barra.

<img src="../website/assets/mobile-telecomando.png" width="280" alt="Telecomando per la diretta di Orizzonti con pulsanti per cambiare canale">
<img src="../website/assets/mobile-telecomando-vod.png" width="280" alt="Telecomando per un video con salti indietro di 10 secondi e avanti di 30 secondi">

**Opzioni riproduzione** raccoglie audio, sottotitoli, qualità, timer e interruzione. In orizzontale navigazione e riproduzione si affiancano. I comandi non disponibili restano disabilitati. La TV continua a riprodurre anche se chiudi il telecomando o spegni lo schermo del telefono.

Per modificare le liste e le impostazioni della TV usa i comandi sul telefono per navigare nei menu del televisore. Le impostazioni locali del telefono rimangono separate. Il telefono controlla Lume finché l’app è aperta sulla TV. Per accendere la TV, regolare il volume di sistema, cambiare ingresso HDMI o usare altre app occorre il telecomando del televisore.

La TV può autorizzare fino a otto telefoni. In **Opzioni → Collegamenti → Collega telefono → Gestisci collegamenti** puoi revocare un’autorizzazione con il telecomando fisico. Per riconnettere il telefono rimosso scegli **Abbina di nuovo**. Con **Disattiva collegamento** sospendi l’accesso e mantieni gli abbinamenti. I dispositivi abbinati non si scambiano automaticamente liste, preferiti o avanzamenti. Per unire i dati fra profili Video adulti consulta la [guida alla sincronizzazione manuale](PROFILI-VIDEO.md#unire-i-dati-fra-telefono-e-tv).

### Inviare una lista alla TV

Per inviare una lista serve **Lume TV 0.12.0 o successiva** su entrambi i dispositivi.

1. Nel **Telecomando**, scorri fino a **Invia lista alla TV**. Il nome in alto indica la TV di destinazione.
2. Scegli una lista già salvata sul telefono da **Opzioni → Le mie liste**. Sono supportate sia le liste da URL sia quelle importate da file, anche se disattivate sul telefono.
3. Attendi l’invio e la verifica sulla TV. Il telefono mostra il numero di voci e alcuni titoli di esempio. Puoi modificare il **Nome sulla TV**.
4. Premi **Importa sulla TV**. Al termine la lista compare in **Opzioni → Liste e spazio → Le mie liste** sulla TV, con nuovi identificativi locali. Un nome già presente richiede di sceglierne un altro.

La TV riceve le voci attive e i loro metadati, l’eventuale indirizzo di aggiornamento e le impostazioni di accesso e della guida. Preferiti, avanzamenti e associazioni manuali dei canali XMLTV restano sul dispositivo originale. La lista importata sulla TV è una copia indipendente e abilitata. La riproduzione in corso prosegue.

**Annulla** prima della conferma elimina l’invio senza aggiungere liste. Dopo la conferma, **Chiudi** lascia proseguire l’importazione sulla TV. Se il collegamento si interrompe, **Riprova** riprende i blocchi già ricevuti quando ancora disponibili. **Verifica esito** controlla una conferma già inviata. Mantieni Lume aperta sulla TV e i dispositivi sulla stessa rete privata. Se la TV usa una versione precedente, aggiorna Lume per abilitare l’invio.

### Guardare sulla TV

Per avviare un contenuto dal telefono serve **Lume TV 0.12.0 o successiva** su entrambi i dispositivi.

1. Nel player tocca l’icona **Guarda sulla TV**, oppure usa il pulsante nelle schede Video e nei dettagli dei programmi.
2. Viene proposta l’ultima TV abbinata. **Cambia TV** permette di sceglierne un’altra o di collegarla con il QR.
3. Attendi la verifica del contenuto e controlla il nome della TV e il titolo trovato. Premi **Guarda sulla TV** per avviare la riproduzione.
4. Quando la TV conferma che sta riproducendo, il telefono interrompe il proprio player e apre il telecomando.

Per i video viene usato il punto corrente del player del telefono, oppure l’avanzamento locale se scegli dalla scheda del titolo. Nelle schede delle serie viene proposto l’episodio da riprendere o il primo non visto. L’avanzamento già presente sulla TV non sostituisce quello inviato.

La funzione usa i canali integrati e le liste già disponibili sui due dispositivi. Per i servizi online della beta, apri il titolo direttamente sulla TV. Per una lista importata da file, usa la stessa copia su telefono e TV. Puoi prepararla con [Invia lista alla TV](#inviare-una-lista-alla-tv). Se la verifica non trova una corrispondenza univoca, la schermata spiega come procedere e il telefono continua a riprodurre. **Verifica avvio** controlla l’esito di una conferma già inviata dopo un’interruzione della rete. Mantieni Lume aperta sulla TV durante il passaggio.

## Liste personali

Apri **Opzioni → Le mie liste** per aggiungere una lista IPTV in formato M3U o M3U8 che sei autorizzato a usare.

1. Scegli **Aggiungi URL** e indica l’indirizzo HTTPS del servizio. Se hai un file sul dispositivo, scegli invece **Importa file** e aprilo con il selettore documenti di Android.
2. Assegna un nome alla lista. Scegli TV o radio come tipo predefinito per le voci che non lo indicano.
3. Con **Verifica lista** controlla quante voci sono importabili, escluse o duplicate. **Interrompi verifica** conserva i dati inseriti.
4. Conferma con **Importa lista** o, se stai aggiornando una sorgente esistente, **Sostituisci lista**. Lume conserva una copia privata dei file importati. Puoi spostare l’originale senza perdere i canali.

<img src="../website/assets/mobile-liste.webp" width="280" alt="Aggiunta di una lista da URL con nome e scelta tra TV e radio">

### Modificare una lista

Seleziona la lista in **Le mie liste** e apri la voce che ti interessa.

- In **Sorgente** puoi cambiare nome, stato di attivazione, indirizzo o file. Per un indirizzo HTTP devi abilitare **Consenti HTTP per questa lista**. Su HTTP gli indirizzi e i dati di accesso viaggiano in chiaro. I permessi per loghi e guida sono separati.
- In **Lettura e contenuti** puoi impostare formato, codifica, gruppi, aggiornamento e [riconoscimento dei video](#se-video-non-compare).
- In **Accesso ai server** puoi configurare intestazioni delle richieste, server autorizzati, cookie e HTTP per i loghi.
- In **Stato e ultima importazione** trovi informazioni sull’ultima verifica e i motivi degli eventuali scarti.

**Indietro** conserva i campi quando torni dalle sottosezioni. Prima di uscire conferma con **Salva modifiche**.

In **Canali**, apri **Filtri → Lista** per scegliere la sorgente. Usa **Gruppi** per restringere l’elenco. Scegli **Tutti i gruppi** per togliere il filtro. Preferiti e cambio canale restano distinti per TV, radio e sorgente.

Gli aggiornamenti conservano l’ultima copia valida e mantengono la riproduzione in corso. Se disattivi una lista, puoi riattivarla con tutti i suoi dati. **Eliminare una lista** interrompe la sua riproduzione e rimuove anche i preferiti, la guida e gli avanzamenti associati.

Puoi salvare fino a **10 liste**. Lume legge fino a **500.000 voci per sorgente** e importa fino a **un milione di voci complessive**. Il limite di **256 MiB** comprende anche le liste incluse nella stessa sorgente. Puoi scorrere i canali in continuo e cercare nell’intera lista.

### Guida e archivio

In **Guida e archivio** aggiungi gli indirizzi della guida personale XMLTV, anche compressa in gzip o xz. Controlla gli orari, abbina i canali e configura l’eventuale archivio. La guida personale permette di cercare i programmi e consultare fino a sette giorni di storico, secondo i dati ricevuti.

Se la lista non indica indirizzi XMLTV, Lume cerca i canali riconosciuti in tutta la propria guida, anche fuori dal catalogo integrato. I loghi della lista hanno la precedenza. EPGShare IT1 può completare i loghi mancanti e i programmi attuali e futuri dei canali ancora privi di palinsesto. I dettagli indicano la fonte. Lume rispetta le esclusioni manuali e la disattivazione della guida.

Per rivedere un programma serve anche un servizio che offra la riproduzione dall’archivio. Nella guida scegli **Rivedi dall’archivio** o **Guarda dall’inizio** quando disponibile. Con **Torna alla diretta** riprendi la visione in tempo reale. Lume non registra i programmi sul dispositivo.

Liste, guida personale e avanzamenti restano sul dispositivo e sono esclusi da AURA e dalla Home dei launcher. Consulta i [formati e i limiti delle liste personali](personal-playlists.md) per i dettagli su codifiche, liste incluse e direttive di accesso.

Quando apri il selettore documenti, si applicano le [regole di riproduzione in background](#radio-e-multitasking) del telefono.

### Liberare spazio

Da un profilo adulto apri **Opzioni → Spazio utilizzato**. **Ottimizza spazio** comprime i dati di una lista alla volta. **Svuota cache video** elimina immagini, schede scaricate e cataloghi locali dei servizi per tutti i profili. Liste, preferiti, riprese e associazioni manuali restano salvati.

## Video on demand

### Video nella beta 14

Tocca **Video** nella barra inferiore. In alto trovi **Cerca**, **Servizi** e **Profili**. Scorri in orizzontale la barra sotto il titolo per raggiungere **Raccolte** e, se hai incluso video personali, **Categorie**.

1. In un profilo adulto tocca **Servizi**. Per vedere solo i video personali lascia la spunta su **Le mie liste** e toglila dai servizi online. Per scegliere alcune liste tocca **Scegli liste**, cerca i nomi e spunta quelli che ti interessano. Tocca **Usa selezione**. Puoi aggiungere anche singoli servizi online.
2. Tocca **Mostra risultati** per salvare la scelta del profilo. La schermata rimane la stessa anche se hai scelto una sola lista. **Tutte le fonti disponibili** include anche le fonti che attiverai in seguito. Per importare o modificare una lista continua a usare [Opzioni → Le mie liste](#liste-personali).
3. In **Tutti**, scorri a destra o a sinistra sul riquadro in alto per cambiare proposta. Con più titoli il carosello avanza ogni 10 secondi mentre è visibile e non lo stai usando. Tocca la copertina per aprire la scheda. **Vedi tutti** accanto a una riga apre i risultati della raccolta.
4. Tocca **Cerca**. Per cercare una puntata della tua lista prova `Orbita 2x1`. Per trasformare `commedie anni 90` in criteri di ricerca, scegli **Usa come filtri**. Dentro una raccolta puoi scegliere **Cerca in tutti i video** e poi **Torna alla ricerca precedente**.
5. Con **Ordina** puoi scegliere, per esempio, **Aggiunti di recente** o **Valutazione più alta**. In **Filtri** puoi combinare anno, durata, genere, lingua e voto minimo. In **Continua a guardare** prova **Tempo residuo → Entro 30 minuti**. Conferma con il pulsante in basso. **Azzera filtri** conserva le fonti scelte.

Tocca i tre puntini o tieni premuta una copertina per aprire le azioni rapide. Se il titolo è presente in più liste, scegli la copia desiderata. Per i video personali già iniziati puoi scegliere **Dall’inizio** o **Rimuovi da Continua a guardare**. Quando compare **▶** sulla copertina puoi toccarlo per avviare direttamente il video.

Per ritrovare le proposte del carosello, torna in **Tutti** con **Ordina → Predefinito** e senza filtri o testo di ricerca. Puoi mantenere le fonti scelte in **Servizi**.

Da **Raccolte → Salva raccolta** assegna un nome alla ricerca. Apri **Gestisci raccolte** per rinominarla o eliminarla. Con **Personalizza la home** puoi spostare e nascondere le righe. Per recuperare un video personale nascosto apri **Raccolte → Titoli nascosti**, tocca la copertina e scegli **Mostra di nuovo**.

### Catalogo online

Tocca **Video** nella barra inferiore. Scorri la barra delle sezioni verso sinistra per vedere tutte le voci. Nei profili adulti **Video** riunisce i titoli dei servizi attivi e delle tue liste. Funziona anche senza liste personali.

**Pluto TV**, **La7Play**, **Nexo TV**, **wedotv**, **JustWatch TV Free** e la selezione gratuita di **Rakuten TV** sono attivi dal primo avvio, senza account. Da **Servizi → Gestisci servizi e accessi** puoi collegare **RaiPlay** e **Mediaset Infinity**. I servizi online sono esclusi dai profili bambini. Alcuni contenuti includono pubblicità. La beta non include **Rivedi la TV**.

**wedotv** mostra i film e le puntate per cui il servizio indica l’audio italiano. Se hai già scelto un gruppo di fonti, aggiungi **wedotv** in **Video → Servizi** e scegli **Mostra risultati**. Per una serie apri **Stagioni ed episodi** e scegli la puntata. Alcuni film sono disponibili solo in fascia notturna.

**JustWatch TV Free** mostra film e puntate con audio dichiarato in italiano. Se lo avevi disattivato, riattivalo in **Servizi → Gestisci servizi e accessi → JustWatch TV Free → Attiva in Video**. Se usi un filtro personalizzato, aggiungilo in **Video → Servizi** e conferma con **Mostra risultati**. Per avviare un film scegli **Guarda**. Per le serie seleziona una puntata. Il lettore richiede un dispositivo compatibile con Widevine e una licenza valida per il titolo. Apri **Cambia fonte** quando è disponibile un’altra edizione.

#### Trovare un video

- Scegli **Tutti**, **Film** o **Serie** e usa **Cerca**. Scorri verso l’alto nella griglia. Lume carica le righe successive mentre ti avvicini alle ultime copertine.
- Tocca **Servizi** e spunta le fonti da esplorare insieme. Puoi combinare più servizi con **Le mie liste**. Scegli **Mostra risultati** per salvare la selezione nel profilo su questo dispositivo. **Indietro** annulla le modifiche.
- **Servizi (2)** indica che stai esplorando due fonti. Per ripristinare il catalogo completo seleziona **Tutte le fonti disponibili** e conferma con **Mostra risultati**. Le nuove fonti attive saranno incluse automaticamente. I servizi attivi esclusi dal filtro continuano ad aggiornarsi. Togliere una spunta lascia aperta la sessione del servizio.
- In **Film** o **Serie** scegli **Ordina** per titolo, anno o durata. L’ordine si applica all’intera selezione e resta salvato per profilo e sezione. Ordinare i risultati di una ricerca lascia invariato l’ordine della sezione. Per tornare alla vista iniziale scegli **Predefinito**. **Continua a guardare** mantiene l’ordine di ripresa.
- In **Filtri** imposta anno di uscita, durata, genere o **Cast e regia** e scegli **Mostra risultati**. Per rimuoverli seleziona **Azzera filtri** e conferma. Un limite di tempo esclude i titoli privi di durata. Puoi trovarli con **Senza durata**. Lo stesso vale per **Senza anno**. Per esempio, combina un decennio e **Entro 90 minuti** per trovare un film breve.
- **Documentari** e **Aggiunti di recente** mostrano le raccolte disponibili nelle fonti selezionate. Per esempio, se includi **Nexo TV** trovi in **Aggiunti di recente** la selezione **Nuovi Arrivi** del servizio.
- In **Preferiti** trovi i titoli salvati nel profilo. Con **Continua a guardare** riprendi i video delle liste personali e di Rakuten TV. Lume non salva la posizione di visione per gli altri servizi, compreso Nexo TV.

#### Aggiornamento del catalogo

Al primo utilizzo i titoli compaiono man mano che arrivano dai servizi. In seguito **Video** apre subito il catalogo salvato sul telefono. Con **Cerca** trovi nel catalogo locale i titoli delle fonti selezionate, anche quelli che non hai ancora raggiunto scorrendo. Lume usa i dati delle fonti e le schede TMDB già associate. Se alcune informazioni mancano, i filtri possono escludere titoli. Aprendo una scheda, puoi ottenere altri dati da [TMDB](tmdb.md#funzionamento) se la funzione è attiva.

Lume richiede ad Android un aggiornamento ogni sei ore su reti senza limiti di consumo. L’orario effettivo dipende dal dispositivo. Se apri **Video** con il catalogo scaduto o tocchi **↻** per aggiornarlo subito, Lume può usare anche i dati mobili. Se una fonte risponde solo in parte, Lume conserva i titoli già noti e puoi toccare **Riprova**.

#### Scegliere dove guardare un titolo

1. Tocca una copertina. Se Lume riconosce il titolo in più fonti, le riunisce in una scheda. Controlla il nome della fonte selezionata.
2. Se vedi **Cambia fonte**, toccalo. Il numero indica quante fonti sono disponibili. In **Dove guardare** scegli il servizio o la copia della tua lista. La scheda si aggiorna senza avviare il video.
3. Per un film scegli **Guarda**. Per una serie trovi **Stagioni ed episodi** nella scheda. Scorri fino alla stagione che ti interessa e tocca la puntata. Il pulsante **Episodi**, quando presente, porta direttamente all’elenco. Il video si apre nel lettore di Lume.
4. Per conservare un titolo online nel profilo attivo scegli **Salva nei preferiti**. Se disattivi una fonte, i suoi preferiti tornano visibili quando la riattivi.

#### Rakuten TV in modalità ospite

La visione richiede Widevine integrato in Android e una licenza per il titolo scelto. Se Rakuten TV rifiuta la licenza o il dispositivo non soddisfa i requisiti di protezione, il lettore mostra un messaggio e interrompe i tentativi automatici.

Tocca il video e poi l’ingranaggio **Audio e opzioni**. In **Qualità video** puoi controllare la risoluzione in riproduzione, scegliere una traccia per il video corrente o attivare **Risparmio dati** anche per i prossimi video. Con **Automatica** Lume adatta la qualità alla connessione. Per film ed episodi gratuiti richiede fino al Full HD in base allo schermo. La risoluzione effettiva dipende anche dal titolo e dal dispositivo.

Quando la visione è autorizzata, Lume salva la posizione sul dispositivo per il profilo adulto attivo. Nella scheda scegli **Riprendi** o **Dall’inizio**. Per le serie puoi anche selezionare la singola puntata con **Riprendi da…** o scegliere **Ricomincia** accanto alla puntata. Se un video manca da **Continua a guardare**, cerca il titolo e riapri la scheda.

Per eliminare le posizioni del profilo attivo apri **Servizi → Gestisci servizi e accessi → Rakuten TV → Cancella le posizioni di visione** e conferma con **Cancella**. I preferiti restano salvati.

#### Gestire i servizi e gli account

Apri **Servizi → Gestisci servizi e accessi** nel catalogo online oppure **Opzioni → Servizi video**.

- Per **Pluto TV**, **La7Play**, **Nexo TV**, **wedotv**, **JustWatch TV Free** e **Rakuten TV** scegli **Disattiva in Video** o **Attiva in Video**. La scelta vale per tutti i profili adulti del dispositivo.
- Per **RaiPlay** inserisci email e password del tuo account e tocca **Accedi**. Lume invia le credenziali direttamente a RaiPlay e non le salva.
- Per **Mediaset Infinity** tocca **Genera codice**. Con un altro dispositivo inquadra il QR oppure apri `account.mediasetinfinity.mediaset.it/tv` e inserisci il codice. Conferma il collegamento. Se Lume mostra più profili Mediaset, scegli quello da usare. Sono inclusi solo i contenuti gratuiti. Infinity+ è escluso.

Per scollegare un account, seleziona il servizio e scegli **Esci e disattiva**. La sessione resta solo in memoria e termina anche quando cambi profilo Lume, il sistema chiude il processo dell’app o l’accesso scade.

**Se un titolo non parte**, controlla lo stato del servizio in **Servizi → Gestisci servizi e accessi**. Se leggi **Accesso scaduto**, accedi di nuovo. Se il catalogo è incompleto, scegli **Riprova**. Se un preferito di una beta precedente non si apre, cerca di nuovo il titolo e salva la nuova scheda. La disponibilità dipende dal servizio, dal territorio e dalla compatibilità del dispositivo con la protezione del video.

### Video delle liste personali

Nella versione stabile 0.17.0, **Video** compare tra **Canali** e **Radio** quando almeno una lista abilitata contiene video riconosciuti. Al primo caricamento Lume prepara il catalogo sul dispositivo. Quando torni in **Video** riutilizza i dati già pronti, anche con liste grandi.

<img src="../website/assets/mobile-vod.webp" width="280" alt="Sezione Video sul telefono con film e serie di una lista dimostrativa">

Nella stabile 0.17.0 apri **Altro → Profili** dalla pagina iniziale di Video oppure **Filtri → Profili** dalla griglia dei titoli. Nella beta 14 usa **Video → Profili**. Consulta la [guida ai profili](PROFILI-VIDEO.md) per scegliere le categorie consentite ai bambini o sincronizzare i progressi tra due profili adulti.

### Se Video non compare

Nella **beta 14**, da un profilo adulto apri **Opzioni → Servizi video** e attiva almeno una fonte. Se **Video** si apre ma manca una fonte, in **Servizi** scegli **Tutte le fonti disponibili**. Conferma con **Mostra risultati**.

Nella stabile 0.17.0 serve una lista con video riconosciuti. Se mancano i video di una lista personale, controlla queste impostazioni in qualsiasi versione.

1. Apri **Opzioni → Le mie liste**, scegli la lista e controlla che sia attiva in **Sorgente**.
2. Apri **Lettura e contenuti → Tipo dei contenuti**. Per una lista mista scegli **Automatico**. Con **Tutte dirette** o **Tutti video on demand** forzi un solo tipo per tutta la lista, anche se hai definito regole per i gruppi.
3. In modalità automatica, **Riconoscimento VOD → Prudente** è la scelta iniziale. Prova **Esteso** se la lista usa gruppi come *Film* o *Serie* insieme a file video come `.mp4` o `.mkv`. Per questo criterio servono entrambi gli indizi.
4. In **Regole per i gruppi** puoi indicare quali gruppi contengono dirette e quali video. Se due regole riguardano la stessa voce, prevale **Dirette**.
5. Seleziona **Salva modifiche** e torna al catalogo. Per verificare casi particolari consulta i [criteri di riconoscimento](personal-playlists.md#riconoscimento-dei-contenuti).

<img src="../website/assets/mobile-lettura.webp" width="280" alt="Impostazioni di Lettura e contenuti con tipo dei contenuti e riconoscimento VOD">

<a id="video-beta"></a>

<a id="comandi-di-video-nella-0160-beta7"></a>

### Comandi di Video

Questa sezione e la successiva descrivono la libreria personale della **stabile 0.17.0** e della **beta 12**. Per la nuova schermata unica consulta [Video nella beta 14](#video-nella-beta-14).

Sul titolo in evidenza tocca **Guarda** o **Riprendi** per avviare la visione. Usa **La mia lista** per salvare un film, **Segui** per seguire una serie o l’icona **ⓘ** per aprire i dettagli.

- In **Continua a guardare** e **Prossima puntata** tocca **▶** per avviare subito il video. Tocca il resto della copertina per aprire la scheda. Tieni premuta la copertina per le azioni rapide, tra cui **Dall’inizio** se hai già iniziato la visione.
- In **Esplora per categoria** tocca un gruppo o **Generi**. Anche in **Categorie della lista** basta un tocco sul nome per vedere i titoli. **Per te** propone titoli in base alle scelte del profilo attivo.
- Dalla home tocca **Altro** e scorri la barra per trovare **Anno e altri filtri**, **Raccolte** e **Profili**. Nella griglia usa **Filtri** e **Ordina**.
- Se cerchi in una raccolta, tocca la **×** accanto a **In …** per estendere la ricerca a tutti i video. **Torna a …** ripristina la raccolta. Scorri i comandi sopra i risultati per vedere le altre scelte. Per esempio, cerca `commedie anni 90` e tocca **Usa come filtri**. Se compare **Intendevi …?**, tocca il suggerimento per correggere il testo.

Nella scheda di una serie scorri fino a **Stagioni ed episodi**, scegli la stagione e tocca la riga della puntata per guardarla o riprenderla. Tocca **ⓘ** accanto alla puntata per leggerne i dettagli. Nella scheda del titolo l’icona **Guarda sulla TV** permette di inviare proprio quella puntata al televisore collegato.

### Trovare un titolo

Tocca **Film**, **Serie** o **La mia lista**. **Mostra tutto** apre una raccolta completa. Se tocchi **Cerca** da lì, la ricerca resta dentro la raccolta. Puoi accedere a **Film** e **Serie** anche in orizzontale.

- I tre puntini accanto a una categoria permettono di scegliere **Fissa in alto** o di aprire il gruppo di una singola lista. Le categorie fissate e quelle usate di recente compaiono per prime.
- Con **Ordina** scegli l’ordine dei titoli. In **Filtri** scegli lista, genere, anno e durata. Usa la **×** accanto a un filtro per rimuoverlo. **Nuovi arrivi** compare se la lista offre questa raccolta. Con **Indietro** torni alla ricerca precedente.
- Puoi omettere gli accenti, invertire le parole o aggiungere l’anno al titolo. Per la seconda stagione, primo episodio di *Orbita*, cerca `Orbita 2x1` o `Orbita S2E1`. **Guarda S2 E1** avvia quella puntata. **Vai alla serie** apre la scheda della serie.
- Se non trovi il titolo, scegli **Modifica ricerca**. Quando hai limitato la ricerca, **Cerca in tutti i video** mantiene il testo e rimuove i filtri.

### Trame, locandine e trailer

Se le informazioni online sono disponibili e attive, all’apertura della scheda Lume può aggiungere trama, anno, cast e immagini da TMDB. Nella beta queste informazioni sono disponibili anche per i servizi attivi nei profili adulti. Se manca una corrispondenza scegli **Associa il titolo**. Se è sbagliata, usa **Correggi abbinamento**. Per escludere il titolo scegli **Non associare questo titolo**.

Scorri fino a **Cast e regia** o **Cast e ideazione** e tocca un nome selezionabile. Nella beta puoi trovare altri titoli della stessa persona nei cataloghi dei servizi attivi, se i titoli sono abbinati a TMDB. Se hai una libreria personale, la filmografia nelle liste si apre direttamente o con **Nelle mie liste**. I suggerimenti per saga, genere o somiglianza dipendono dai titoli disponibili.

Con **Trailer in italiano** o **Trailer in inglese** guardi un video di YouTube nel lettore di Lume. Se manca un trailer per il lettore o la riproduzione fallisce, nella beta i profili adulti possono aprire un collegamento ufficiale a YouTube o Vimeo, quando disponibile. Guardare il trailer lascia invariata la posizione del film o dell’episodio.

In **Opzioni → Informazioni sui video** scegli **Disattiva informazioni online** per interrompere le ricerche su TMDB. I cataloghi e la riproduzione restano disponibili. Con **Svuota schede scaricate** elimini schede e immagini conservando gli abbinamenti manuali. [Quali dati riceve TMDB](tmdb.md#funzionamento).

### Riprendere un video

Tocca una copertina delle tue liste per aprire la scheda. **Guarda** avvia il video, **Riprendi** torna al punto salvato e **Dall’inizio** riparte da zero. Se la descrizione è lunga, tocca **Trama completa**. Per scegliere una puntata vai a **Stagioni ed episodi**. Con **Guarda sulla TV** puoi inviare anche la puntata trovata con la ricerca.

Dalla pagina principale di **Video** cambia sezione con la barra inferiore. Nelle raccolte e nelle schede la freccia **Indietro** torna al livello precedente.

**Segna come visto** cambia il comando in **Riguarda**. **Segna come non visto** azzera la posizione. **Rimuovi da Continua a guardare** nasconde il titolo e conserva il punto raggiunto. Puoi ripristinarlo con **Mostra in Continua a guardare**. Queste scelte sono indipendenti da **La mia lista**. Se il video non si avvia, Lume conserva il punto salvato anche dopo un tentativo di ripartire dall’inizio.

La scheda della serie propone l’episodio in corso o il primo non visto. Nel player trovi **Episodio successivo**. A fine puntata scegli **Guarda il prossimo episodio** per avviarlo. Il passaggio è manuale e il timer di arresto continua a scorrere.

### Comandi durante la visione

Tocca il video per mostrare o nascondere i comandi. Durante la riproduzione scompaiono dopo circa cinque secondi. In pausa restano disponibili. Le icone hanno nomi leggibili dai lettori di schermo.

Usa **−10 s** o **+30 s** per un salto rapido. Per cercare una scena, trascina la barra. Vedi il tempo selezionato e, se disponibile, un fotogramma. Rilascia per confermare il salto o usa **Indietro** per annullarlo.

La barra distingue il punto raggiunto, la parte già caricata e quella ancora da caricare. Quando non stai cercando una scena, il primo **Indietro** chiude i comandi e il successivo torna al catalogo. L’ingranaggio apre **Audio e opzioni** per tracce, sottotitoli, qualità e timer. I tre puntini di **Altro** raccolgono **Dall’inizio**, **Solo audio** e **Capitoli** quando la lista fornisce un indice.

Per i video delle liste personali, Lume usa una riserva di riproduzione e una cache locale temporanea con quota automatica. I dati video vengono eliminati al cambio di contenuto, alla fine o interruzione definitiva del video e alla chiusura dell’app. Pausa, ricerca delle scene e riconnessione dello stesso contenuto mantengono la cache. Il mini player mantiene la sessione finché il video continua. Chiudendo l’app dalle attività recenti si interrompe anche il VOD in modalità Solo audio. Dopo una chiusura forzata, eventuali residui vengono rimossi al successivo avvio. Il caricamento anticipato dà precedenza al video che stai guardando. Durata della riserva e disponibilità delle anteprime dipendono dalla sorgente e dal dispositivo. Non equivale a un download offline del film.

## Backup e ripristino

**Per i video delle liste personali, il backup comprende la cronologia e i preferiti del solo profilo principale.** Gli abbinamenti tra telefono e TV, i preferiti dei servizi online e le posizioni di Rakuten TV restano esclusi. Per unire i dati fra due profili adulti usa la [sincronizzazione manuale dei profili](PROFILI-VIDEO.md#unire-i-dati-fra-telefono-e-tv), disponibile dalla versione 0.14.0.

Apri **Opzioni → Backup e ripristino → Crea backup**. Inserisci due volte una password da 8 a 128 caratteri e tocca **Crea e scegli dove salvare**. Scegli la cartella dal selettore documenti Android. Il file `.lumebackup` contiene anche le configurazioni di accesso delle liste ed è protetto dalla password. Conservala per poterlo riaprire.

Per recuperare i dati, scegli **Ripristina backup**, seleziona il file, inserisci la password e tocca **Verifica backup**. L’anteprima permette di scegliere singole liste e categorie prima di confermare **Ripristina dati selezionati**.

- Le liste mancanti vengono aggiunte. Quelle già presenti conservano contenuti e impostazioni. Nomi uguali vengono distinti.
- Preferiti, La mia lista e nascosti vengono uniti mantenendo l’ordine dei preferiti attuale.
- Gli avanzamenti già presenti hanno la precedenza, compresi Visto/Non visto e visibilità in Continua a guardare.
- La categoria **Preferenze di riproduzione** applica audio, sottotitoli, qualità e cambio canale del backup. Deselezionala per mantenere le preferenze attuali.

I dati di liste escluse possono essere ignorati se non trovano la stessa lista sul dispositivo. Scelta dell’interfaccia, consenso AURA e pubblicazione nella Home restano propri del dispositivo. Il file non include video o immagini dei contenuti.

Sono necessari un gestore documenti compatibile e spazio temporaneo per la verifica. Password errata o file danneggiato mostrano un errore nella pagina e permettono di riprovare.

## Installazione e primo avvio

Serve uno **smartphone con Android 6.0 o successivo** collegato a Internet. Se hai già una versione ufficiale, puoi [aggiornare Lume TV](#aggiornare-catalogo-guida-e-applicazione) senza disinstallare l’app. Per tornare dalla beta alla stabile, attendi una versione stabile con codice di versione superiore.

1. Apri il [download della versione stabile](../README.md#scarica) e tocca **Scarica Lume TV** per salvare il file APK. Per usare il catalogo unificato, scegli invece **LumeTV-0.18.0-beta.14.apk** tra gli allegati della [beta 14](https://github.com/pjor94/LumeTV/releases/tag/v0.18.0-beta.14). Puoi anche compilare il [codice corrente](../README.md#compilazione). La build debug si trova in `app/build/outputs/apk/debug/app-debug.apk`.
2. Trasferisci il file sul telefono e aprilo dal gestore file. Se Android lo richiede, autorizza quel programma a installare applicazioni.
3. Conferma l’installazione e apri **Lume TV**.
4. Nella sezione **Canali**, tocca il nome del canale che vuoi guardare.

Il **Catalogo Lume** è incluso nell’APK. Con una connessione a Internet puoi guardare le dirette in **Canali** o ascoltare le stazioni in **Radio** senza registrarti o aggiungere liste. Catalogo, guida e loghi si aggiornano quando la connessione è disponibile.

Se Android segnala una firma incompatibile con l’app già installata, leggi [Se qualcosa non funziona](#se-qualcosa-non-funziona) e [crea un backup](#backup-e-ripristino) prima di disinstallarla. La disinstallazione cancella i dati locali.

## Scegliere l’interfaccia

Tocca **Opzioni → Interfaccia**. Con **Automatica** Lume apre i comandi touch sui telefoni e quelli per telecomando su TV, tablet e altri dispositivi. Scegli **Smartphone** o **TV** per usare sempre la stessa interfaccia.

Se parti dalla modalità TV, apri **Opzioni → Interfaccia e telecomando → Interfaccia → Smartphone** per passare ai comandi touch. La scelta rimane salvata sul dispositivo. Catalogo, guida e preferiti restano disponibili.

## Navigare tra le sezioni

Usa la barra inferiore per cambiare sezione. **Video** compare tra **Canali** e **Radio** quando almeno una lista abilitata contiene film, serie o altri video oppure, nella [beta 0.18.0-beta.14](#catalogo-online), quando è attiva una fonte online. Nella beta i profili bambini possono aprire **Video** anche senza liste per cambiare profilo.

| Sezione | Cosa puoi fare |
| --- | --- |
| **Canali** | Sfogliare il catalogo, cercare un canale e aprire la diretta |
| **Video** | Consultare le liste abilitate e, nella beta, guardare film e serie dai servizi online |
| **Radio** | Cercare una stazione per nome o città, ascoltarla e ritrovare preferite e recenti |
| **Guida** | Consultare il palinsesto di un canale alla volta |
| **Scopri** | Cercare tra i programmi in onda, in arrivo o della serata |

In alto trovi **Telecomando**, il pulsante di aggiornamento con la freccia circolare e **Opzioni**. La pagina comprende interfaccia, cambio canale, qualità e consumo dati, aggiornamenti, collegamento con AURA, informazioni e licenze.

Nella beta, in **Opzioni → Informazioni**, tocca **Condividi Lume TV** per inviare il link al sito con un’app a tua scelta. **Lascia una stella su GitHub** apre la pagina del progetto.

## Cercare e guardare un canale

<img src="screenshots/smartphone/catalog.png" width="280" alt="Catalogo Lume sul telefono con canali e palinsesto reale alla data della cattura">

In **Canali**, ogni riga mostra il numero, il nome, il logo quando disponibile e il programma in onda, quando presente nel palinsesto.

- Tocca una riga per aprire la diretta. Usa **Tutti**, **Preferiti** o **Recenti** per cambiare elenco.
- Scrivi il nome o il numero in **Cerca un canale**. Per cercare anche nel palinsesto apri **Filtri → Cerca canali, gruppi e programmi**.
- Apri **Gruppi** per restringere l’elenco. Nel catalogo integrato trovi anche **Rai** e **Mediaset**.
- In **Filtri** scegli **Qualità e lingua** o passa dalla vista estesa a quella compatta per vedere più canali alla volta.

I canali senza palinsesto restano guardabili. La disponibilità delle dirette dipende dalle emittenti, dalla rete e dai diritti territoriali.

### Ordinare i canali

Apri **Filtri → Ordina**. Negli elenchi con più di 50 canali usa **Vai alla posizione** per raggiungere una riga senza scorrere tutta la lista. La posizione dipende dall’ordine scelto, il numero del canale resta lo stesso.

Per creare un ordine personale apri **Gestisci** o **Filtri → Gestisci canali**. Scegli se modificare tutti i canali o il gruppo selezionato. Con **Sposta canale** trascina la riga o indica la posizione, poi salva.

Per spostare più canali insieme tocca **Seleziona**, scegli fino a 100 canali nell’ordine desiderato e apri **Azioni → Sposta in ordine di selezione**. Usa **Annulla modifica** per tornare all’ordine precedente.

Per provare la numerazione italiana apri **Gestisci canali → Strumenti → Numerazione italiana**. Controlla gli abbinamenti proposti in base ai nomi prima di salvare. Nella [guida alla gestione dei canali](CANALI-0.15.0.md) trovi anche come intervenire su singoli gruppi.

## Salvare i preferiti

Tocca il cuore accanto a un canale per salvarlo. Per vedere l’elenco apri **Canali → Preferiti** o **Radio → Preferiti**.

Apri **Opzioni → Canali e preferiti** per riordinare i preferiti. Trascina la maniglia oppure tocca un canale, scegli **Sposta**, usa **Su / Giù** e premi **Salva**. **Indietro** annulla lo spostamento. I numeri originali restano invariati.

Nella gestione puoi scegliere **Nascondi canale**. Il canale sparisce dal catalogo, dalla guida, dalla ricerca e dal cambio canale. La diretta già in corso continua. Per mostrarlo di nuovo apri **Nascosti**, scegli il canale e premi **Ripristina canale**. Il cuore e la posizione vengono mantenuti, anche aggiornando o disattivando una lista. Eliminare la lista rimuove le personalizzazioni associate.

Per rimuovere un preferito, tocca di nuovo il cuore. Puoi gestire i preferiti anche dai programmi della Guida e di Scopri, dai controlli della diretta e dall’elenco canali aperto durante la visione.

## Consultare la Guida

<img src="screenshots/smartphone/guide.png" width="280" alt="Guida sul telefono con selettore del canale e programmi di esempio">

Apri **Guida** dalla barra inferiore. Il palinsesto viene mostrato per un canale alla volta.

1. Tocca il nome del canale seguito da **Cambia** e scegli il canale da consultare.
2. Apri **Filtri** e seleziona **Da adesso** o **Stasera**. Per la guida di una lista personale puoi anche usare **Scegli giorno** e **Cerca nella guida** quando disponibili.
3. Scorri i programmi oppure usa **Cerca un programma**. La ricerca riguarda il canale selezionato.
4. Tocca un programma per leggere titolo, orari e descrizione, quando disponibile.
5. Scegli **Guarda il canale ora** per aprire la diretta attuale. Per i programmi futuri puoi anche [impostare un avviso](#impostare-un-avviso).

Il pulsante di riproduzione accanto al selettore del canale apre direttamente la diretta. Se manca il palinsesto, l’azione **Guarda [nome del canale]** permette comunque di guardarlo.

## Scoprire cosa guardare

Apri **Scopri** per visualizzare **Cosa guardare**. Tocca **Filtri** per scegliere la fascia oraria o limitare la ricerca ai preferiti.

- **Ora** mostra i programmi in onda, con i canali preferiti prima degli altri.
- **Tra poco** mostra il prossimo programma di ogni canale che inizia entro 90 minuti.
- **Stasera** mostra fino a due programmi per canale nella fascia 20:30–24:00 di oggi, secondo il fuso del dispositivo.
- **Solo preferiti** restringe i risultati ai canali che hai salvato. Se il filtro non è visibile, scorri la riga dei filtri in orizzontale.

La ricerca considera titoli, descrizioni e nomi dei canali della fascia selezionata. Tocca un risultato per leggere i dettagli, guardare il canale ora o impostare un avviso per un programma futuro.

## Impostare un avviso

<img src="screenshots/smartphone/programme.png" width="280" alt="Scheda di un programma dimostrativo nella guida sul telefono">

1. Dalla **Guida** o da **Scopri**, apri i dettagli di un programma futuro.
2. Tocca **Avvisami prima dell’inizio**. Il pulsante diventa **Rimuovi avviso**.
3. Per annullarlo, riapri gli stessi dettagli e tocca **Rimuovi avviso**.

Lume mostra il promemoria circa due minuti prima, **mentre l’app è aperta**. Puoi scegliere **Guarda ora** o **Più tardi**. Il canale non cambia automaticamente. Gli avvisi sono locali e non vengono mostrati come notifiche fuori dall’app.

## Usare i controlli della diretta

![Controlli touch in orizzontale durante la diretta dimostrativa di Oltre le vette](screenshots/smartphone/player-landscape.png)

Dalla versione 0.11.0, aprire un video o una diretta porta subito il player in orizzontale a schermo intero, anche con la rotazione automatica del telefono disattivata. Tornando al catalogo viene ripristinata la rotazione normale.

Tocca il video per mostrare o nascondere i comandi. Durante la riproduzione si nascondono automaticamente. In pausa restano visibili.

| Comando | Azione |
| --- | --- |
| Freccia indietro in alto | Torna al catalogo o alla consultazione da cui hai aperto il canale |
| Cuore in alto | Aggiunge o rimuove il canale dai preferiti |
| Schermo intero / Esci da schermo intero | Passa tra orizzontale a schermo intero e verticale |
| Pulsante centrale | Mette in pausa o riprende la diretta |
| Pulsanti ai lati di pausa/ripresa | Passano al canale precedente o successivo |
| Titolo del programma | Apre i dettagli del programma in onda, se disponibili |
| **Canali** | Apre l’elenco canali mantenendo la diretta in riproduzione |

Orari, avanzamento e descrizione dipendono dai dati disponibili nella guida. Passare tra verticale e schermo intero conserva il player e l’eventuale pausa.

## Cambiare canale durante la visione

Puoi usare i pulsanti precedente/successivo oppure toccare **Canali** e scegliere dall’elenco. Il pulsante di chiusura o **Indietro** richiude l’elenco lasciando il video in riproduzione.

Nell’elenco puoi leggere i programmi in onda e usare i cuori per gestire i preferiti. Scegli **Tutti**, **Preferiti** o il nome di un gruppo, quando presente. La scelta vale anche per i pulsanti precedente e successivo su quella sorgente. Se compare **Torna a** con il nome del canale precedente, toccalo per riaprirlo.

Per cambiare canale solo fra i preferiti apri **Opzioni → Cambio canale → Solo preferiti**. Per scorrere tutta la sorgente scegli **Tutte le emittenti** e verifica di avere selezionato **Tutti** nell’elenco durante la diretta.

## Aggiornare catalogo, guida e applicazione

Mentre usi l’app, Lume aggiorna il **catalogo delle dirette ogni 24 ore** e la **guida ogni sei ore**. Tocca la freccia circolare in alto per aggiornare le dirette, la guida e il [catalogo dei servizi video](#aggiornamento-del-catalogo). In caso di errore vengono conservati i dati già scaricati.

Puoi installare la versione stabile senza aderire al programma beta. Gli aggiornamenti ufficiali conservano le liste, i preferiti e le impostazioni.

1. Apri **Opzioni → Aggiornamenti → Controlla ora**.
2. Se è disponibile una nuova versione compatibile, tocca **Scarica e aggiorna**.
3. Attendi il download e la verifica. Se richiesto, consenti a **Lume TV** di installare applicazioni.
4. Conferma nel programma di installazione Android e riapri Lume TV.

Il controllo automatico avviene all’avvio, se sono trascorsi almeno 30 minuti dall’ultimo controllo riuscito, e ogni 30 minuti mentre usi l’app. Quando nel catalogo compare l’avviso di una nuova versione, scegli **Aggiorna** per aprire la schermata Aggiornamenti oppure **Più tardi** o **Indietro** per rinviare l’avviso al prossimo avvio. Durante una diretta l’avviso compare solo al ritorno nel catalogo. Il pulsante di aggiornamento nel catalogo resta disponibile anche dopo il rinvio.

Per provare le novità in anteprima, apri **Opzioni → Aggiornamenti** e attiva **Partecipa al programma beta**. La scelta vale sul dispositivo ed è disattivata all’installazione. Se hai spento i controlli automatici, usa **Controlla ora**. Lume segnala le versioni di prova prima del download.

Per uscire, deseleziona la stessa voce. L’app conserva la versione installata e proporrà la prossima stabile con un codice di versione superiore.

Puoi disattivare i controlli automatici nella stessa schermata. In caso di errore l’app attende un’ora, o più a lungo se GitHub richiede una pausa. Gli aggiornamenti con la stessa firma conservano preferiti e impostazioni. Per la disponibilità delle APK con supporto smartphone, consulta [Versioni e download](GUIDA-UTENTE.md#versioni-e-download).

## Tornare indietro e uscire

L’effetto del pulsante o del gesto **Indietro** di Android dipende dalla schermata aperta.

| Dove sei | Cosa succede |
| --- | --- |
| Dettagli o elenco canali aperti | Chiude il pannello |
| Opzioni | Torna al catalogo precedente |
| Diretta | Torna alla consultazione precedente con il mini player |
| Ricerca | Chiude prima la tastiera o la ricerca |
| Radio, Preferiti, Guida o Scopri | Torna a Canali |
| Home di Canali | Chiude la schermata dell’app senza conferma |

Le radio e la TV in modalità **Solo audio** continuano anche lasciando l’app o bloccando lo schermo. La TV video può proseguire in **Picture in Picture**, quando disponibile e consentito. Senza PiP la riproduzione video si interrompe uscendo. Per terminare l’ascolto usa **Interrompi** nel player, nel mini player o nei controlli di sistema. Preferiti e impostazioni rimangono salvati.

## Se qualcosa non funziona

**Vedo l’interfaccia TV sul telefono.** Apri **Opzioni → Interfaccia e telecomando → Interfaccia → Smartphone**. La scelta rimane salvata.

**Un canale Mediaset del Catalogo Lume mostra «Risposta del servizio troppo grande».** [Aggiorna Lume TV](#aggiornare-catalogo-guida-e-applicazione) alla versione 0.17.0 o successiva e riapri la diretta. Puoi mantenere le liste salvate.

**Il canale non ha programmi o descrizione.** Non tutti i canali hanno un palinsesto disponibile. Tocca la freccia di aggiornamento. Puoi comunque aprire il canale dalla sezione Canali o dall’azione Guarda della Guida.

**Un canale si interrompe.** Lume prova a recuperare le interruzioni temporanee e attende il ritorno della connessione quando manca la rete. Se compare un errore, usa **Riprova** o scegli un altro canale da **Canali**.

**I pulsanti precedente e successivo non scorrono tutti i canali.** Tocca **Canali → Tutti** durante la diretta. Verifica anche **Opzioni → Cambio canale → Tutte le emittenti**.

**Android rifiuta l’aggiornamento.** Verifica che il codice della nuova versione sia superiore a quello installato, anche se provieni da una beta. Le versioni di sviluppo possono avere una firma diversa da quella ufficiale. Prima di un’eventuale disinstallazione [crea un backup](#backup-e-ripristino). Disinstallando Lume perdi i dati locali, inclusi quelli degli altri profili Video.

**Vuoi segnalare un problema.** Apri una [segnalazione su GitHub](https://github.com/pjor94/LumeTV/issues) indicando canale, modello del telefono, versione Android e versione di Lume TV, visibile in **Opzioni → Informazioni**. Non pubblicare credenziali o token.

## Dati e collegamento con AURA

Nella beta, Lume contatta i servizi video attivi per aggiornare il catalogo, caricare le immagini e riprodurre i titoli. **Cerca** nella griglia consulta i dati salvati sul dispositivo. Per interrompere gli aggiornamenti di una fonte, apri **Video → Servizi → Gestisci servizi e accessi** e disattivala. Disattivare le [informazioni da TMDB](tmdb.md#cache-e-impostazioni) lascia attivi i servizi video.

Catalogo, guida, preferiti e impostazioni sono conservati sul dispositivo. Ogni telefono e ogni TV mantiene i propri dati locali. Lume non richiede un account e non contiene telemetria. Consulta la [privacy nel README](../README.md#privacy).

Il collegamento con AURA è facoltativo e richiede una versione di Lume configurata per il certificato di AURA. Riguarda i metadati sullo stesso dispositivo. Si abilita o si revoca in **Opzioni → Collegamento con AURA**. I dettagli sono nel [contratto di integrazione](integration-aura.md).

## Radio e multitasking

**Radio** apre il catalogo italiano WLTV. Cerca il nome di una stazione o di una città, oppure usa **Tutti / Preferiti / Recenti**. Il cuore salva la stazione. I recenti comprendono le emittenti avviate correttamente. I pulsanti precedente e successivo passano da una radio all’altra.

La schermata di ascolto mostra stazione, stato e titolo del brano quando fornito dal flusso. Puoi usare pausa/ripresa, precedente/successivo, preferito e **Interrompi**. Tornando al catalogo, il mini player continua a riprodurre e permette di riaprire il player o interrompere. Le radio continuano anche passando ad altre app e bloccando lo schermo. I controlli di sistema e delle cuffie agiscono sulla stessa riproduzione. Chiamate, altre app audio e scollegamento delle cuffie vengono gestiti dal sistema audio Android.

Durante una diretta TV, il pulsante **Picture in Picture** apre la finestra video sui dispositivi compatibili con Android 8 o successivo. Durante la riproduzione il passaggio alla Home può aprirla automaticamente, se consentito dalle impostazioni Android. Chiudendo il PiP la TV si interrompe. Il pulsante **Solo audio** mantiene invece il suono a schermo spento. **Torna al video** ripristina l’immagine. Un flusso che unisce audio e video può continuare a richiedere il traffico di entrambe le tracce anche in modalità solo audio.

**Opzioni → Qualità e consumo dati → Automatica / Risparmio dati** modifica la selezione delle qualità disponibili. Le radio con un solo bitrate mantengono quello dell’emittente. L’audio offload viene abilitato quando il dispositivo e il formato lo consentono. I consumi reali richiedono una prova sul telefono fisico.

**Opzioni** apre una pagina dedicata con le preferenze di riproduzione e le voci dell’app. Sotto ogni voce compare il valore attuale. La freccia in alto e Indietro di Android riportano al catalogo conservando sezione, ricerca e posizione. Durante l’ascolto o la visione, il mini player permette di mettere in pausa, interrompere o riaprire la riproduzione.

Il timer di arresto è disponibile nelle Opzioni riproduzione. Non sono disponibili integrazioni per l’auto.

### Opzioni riproduzione e timer

Durante la visione tocca **Opzioni**. Nella schermata radio scegli **Opzioni riproduzione**. Il pannello permette di scegliere le tracce audio, i sottotitoli e le qualità offerte dal contenuto. Le selezioni specifiche valgono fino alla riapertura o al cambio di stream. **Lingua audio preferita** e **Sottotitoli preferiti** rimangono invece salvati per i contenuti successivi. La qualità indicata in riproduzione può cambiare con la selezione automatica. Il risparmio dati dipende dalle alternative offerte dalla sorgente.

**Timer di arresto** offre 15, 30, 60 o 90 minuti. Il conto continua durante le pause, i cambi di canale e l’ascolto a schermo spento. **Interrompi** lo annulla. **Disattivato** nel pannello permette di annullarlo continuando la riproduzione. Alla scadenza si arrestano anche i tentativi di riconnessione. Il timer appartiene alla sessione e non viene riattivato riaprendo l’app dopo il suo arresto.

Indietro torna dal selettore al pannello e poi al player. Entrando in Picture in Picture il pannello viene chiuso.

---

Lume TV è un progetto indipendente basato sul lavoro di WorldLiveTV / WLTV Group. Non è un’app ufficiale delle emittenti.

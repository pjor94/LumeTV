# Profili Video su TV e smartphone

I profili sono disponibili da Lume TV 0.14.0. Sul telefono puoi scorrere i comandi in orizzontale. Su Android TV e Google TV usa le frecce e **OK**.

- Nella [beta 14](https://github.com/pjor94/LumeTV/releases/tag/v0.18.0-beta.14) apri **Video → Profili**. Il comando è nella testata anche se usi esclusivamente le tue liste.
- Nella [beta 0.18.0-beta.12](https://github.com/pjor94/LumeTV/releases/tag/v0.18.0-beta.12) puoi usare **Video** anche senza liste personali. Nel catalogo unificato scegli **Profili** se non hai video personali oppure **Altro → Profili** se li hai.
- Nella stabile **0.17.0** e nella libreria delle liste personali della beta 12, scegli **Altro → Profili** dalla pagina iniziale di **Video** o **Filtri → Profili** dalla griglia dei titoli.

Se la sezione **Video** non compare, controlla i servizi attivi nella beta o il riconoscimento dei video delle liste personali [sulla TV](GUIDA-ANDROID-TV.md#se-video-non-compare) o [sullo smartphone](GUIDA-SMARTPHONE-ANDROID.md#se-video-non-compare).

<p align="center">
  <img src="../website/assets/tv-profili.png" width="77%" alt="Profili Video su TV con il profilo Principale in uso e la voce Sincronizza con il telefono">
  <img src="../website/assets/mobile-profili.png" width="19%" alt="Profili Video sul telefono con la voce Sincronizza con la TV">
</p>

*Menu di Lume TV 0.17.0 su TV e smartphone con una lista di esempio.*

## Prima configurazione

Il profilo **Principale** conserva la cronologia, i preferiti e le serie salvate prima dell’aggiornamento. Puoi rinominarlo da **Gestisci profili**. Sono disponibili fino a 10 profili su ciascun dispositivo, compreso quello principale.

1. Seleziona **Aggiungi profilo**, scegli un nome e premi **Salva**.
2. Seleziona il nuovo nome nell’elenco. La dicitura **In uso** identifica il profilo attivo. Lume ricorda la scelta alla riapertura.
3. Usa **Gestisci profili** per rinominare o eliminare un profilo. Prima di eliminarlo passa a un altro profilo. Il profilo principale è sempre disponibile.

Ogni profilo ha i propri avanzamenti, titoli visti, preferiti Video, serie seguite, raccolte, ricerche recenti e impostazioni della home Video. Le playlist restano condivise. Se elimini un profilo, perdi i suoi dati locali.

## Catalogo unificato nella beta

Lume ricorda per ogni profilo e sezione l’ordine dei titoli scelto nel catalogo unificato. Ordinare i risultati di una ricerca lascia invariata la preferenza della sezione. Gli ordinamenti delle sole liste personali rimangono separati da quelli del catalogo misto. Ogni profilo adulto ritrova i propri titoli online in **Preferiti**. I titoli di una fonte disattivata tornano visibili quando la riattivi. I profili bambini non possono aprire il catalogo online o gestirne i servizi.

Da **Video → Servizi** spunta una o più fonti e scegli **Mostra risultati**. Lume ricorda il filtro per ogni profilo adulto su questo dispositivo. Per includere anche le fonti che attiverai in seguito, scegli **Tutte le fonti disponibili** nella beta 14 o **Tutti i servizi** nella beta 12. Togliere una spunta lascia aperta la sessione e il catalogo del servizio continua ad aggiornarsi.

Nella **beta 14**, **Le mie liste** include anche le liste future. Con **Scegli liste → Usa selezione** puoi limitarti a liste specifiche. Conferma con **Mostra risultati**. Se disattivi una delle liste scelte, puoi riattivarla in seguito. Una nuova lista con lo stesso nome resta esclusa.

Ogni profilo può conservare fino a 24 raccolte. Nella beta 14 una nuova raccolta può riunire più liste e servizi. Una raccolta salvata in precedenza senza indicare una lista continua a cercare in tutte le liste personali. Per recuperare un titolo nascosto apri **Raccolte → Titoli nascosti**, scegli il titolo e premi **Mostra di nuovo**. Nascondere una riga da **Raccolte → Personalizza la home** cambia solo la pagina iniziale.

**Quando cambi profilo, Lume scollega RaiPlay e Mediaset Infinity.** Per guardarli di nuovo apri **Video → Servizi → Gestisci servizi e accessi** e accedi con il tuo account. Le sessioni restano solo in memoria e terminano anche alla scadenza dell’accesso o quando il processo di Lume si chiude. Per uscire prima scegli **Esci e disattiva** nel servizio. Lume non salva le password.

Quando attivi o disattivi un servizio senza account in **Gestisci servizi e accessi**, la modifica vale per tutti i profili adulti del dispositivo. **Pluto TV**, **La7Play**, **Nexo TV**, **wedotv**, **JustWatch TV Free** e **Rakuten TV** sono attivi al primo avvio. Lume conserva le disattivazioni manuali anche dopo un aggiornamento. Tra i servizi online, solo Rakuten TV supporta la ripresa locale in **Continua a guardare**. Per Rakuten TV e JustWatch TV Free il lettore di Lume usa una sessione ospite. La visione richiede Widevine e una licenza valida per il titolo.

Per ogni profilo adulto Lume salva sul dispositivo le posizioni di visione dei film e degli episodi di Rakuten TV. Queste posizioni restano fuori dal backup delle liste personali e dalla sincronizzazione tra dispositivi. Puoi cancellarle da **Servizi → Gestisci servizi e accessi → Rakuten TV → Cancella le posizioni di visione**. Quando cambi profilo, Lume termina la visita ospite e rimuove dalla Home di Android TV le eventuali voci Rakuten pubblicate con **Guarda successivo**.

**Prima di disinstallare Lume TV**, ricorda che il backup della cronologia e dei preferiti Video riguarda solo le liste personali del profilo principale. I preferiti dei servizi online e le posizioni di Rakuten TV restano sul dispositivo. Consulta le istruzioni per il backup [sulla TV](GUIDA-ANDROID-TV.md#backup-e-ripristino) o [sul telefono](GUIDA-SMARTPHONE-ANDROID.md#backup-e-ripristino). Per unire i dati di due profili adulti usa la sincronizzazione descritta qui sotto.

## Configurare un profilo bambini

1. Da un profilo adulto scegli **Aggiungi profilo bambini**. Al primo utilizzo imposta e conferma un PIN da 4 a 8 cifre.
2. Scrivi il nome e scegli **Scegli categorie**. Cerca una categoria o una playlist e seleziona le righe consentite. Controlla la playlist indicata accanto a ogni nome.
3. Premi **Salva** e seleziona il profilo appena creato. Verifica quali titoli sono disponibili prima di lasciare il dispositivo al bambino.

**Senza categorie selezionate, tutti i Video sono bloccati.** Un titolo con più categorie è visibile quando almeno una è consentita per quella playlist. Due playlist con la stessa categoria richiedono due selezioni distinte. Per modificare l’elenco, torna a un profilo adulto e apri **Gestisci profili → nome del bambino → Categorie consentite**.

Il filtro si basa sulle categorie dichiarate dalla playlist. Un titolo aggiunto a una categoria già autorizzata diventa visibile. Controlla i contenuti dopo gli aggiornamenti della lista. Le nuove categorie richiedono un’autorizzazione esplicita.

**Il profilo bambini filtra solo il catalogo Video.** L’accesso alle altre sezioni e alle impostazioni dell’app rimane libero. Chi può modificare la classificazione della playlist, per esempio scegliendo **Tipo dei contenuti → Tutte dirette**, può aprire quei contenuti fuori da Video. Lume non verifica l’età consigliata dei titoli.

Il PIN è unico per i profili bambini del dispositivo. Per uscire da un profilo bambini occorre inserirlo anche se si passa a un altro profilo bambini. Dopo cinque errori attendi un minuto. Per cambiarlo usa **Cambia PIN bambini** da un profilo adulto e inserisci il PIN attuale. Conservalo in un luogo sicuro. I profili adulti sono liberamente selezionabili da un altro profilo adulto.

## Unire i dati fra telefono e TV

La sincronizzazione è manuale e riguarda i dati delle liste personali dei due profili adulti attivi. Il filtro dei servizi, i preferiti online e le posizioni di Rakuten TV restano su ciascun dispositivo. Controlla quale profilo è selezionato su ciascun dispositivo, anche quando i nomi coincidono. I dati dei due profili si uniscono in entrambe le direzioni.

### Prerequisiti

- Installa Lume 0.14.0 o successiva su entrambi i dispositivi e collegali alla stessa rete locale IPv4. La TV può usare Wi-Fi o Ethernet. Tieni Lume aperta in primo piano.
- Abbina il telefono da **Opzioni → Collegamenti → Collega telefono** sulla TV e **Telecomando** sullo smartphone. Segui la [guida al collegamento](GUIDA-SMARTPHONE-ANDROID.md#telecomando-e-collegamento-tv).
- Attiva le stesse playlist sui due dispositivi. Per una lista da file, usa la stessa copia. Puoi trasferirla prima con **Telecomando → Invia lista alla TV**. Con una lista da URL mantieni lo stesso indirizzo e le stesse impostazioni di accesso.

### Procedura

Apri **Profili** sui due dispositivi. Nella beta 14 il percorso è **Video → Profili**. Nella stabile 0.17.0 e nella beta 12 con video personali usa **Video → Altro → Profili**.

1. Sulla **TV**, scegli **Sincronizza con il telefono**. Verifica il nome del telefono e la data di abbinamento. Selezionalo e premi **Consenti** con il telecomando fisico. Lascia aperta la finestra di attesa.
2. Sul **telefono**, scegli **Sincronizza con la TV**. Seleziona la TV controllando anche l’indirizzo di rete. Conferma con **Sincronizza**.
3. Attendi il riepilogo su entrambi i dispositivi. I conteggi mostrano le modifiche locali e possono quindi essere diversi.

La TV autorizza un solo scambio con il telefono scelto per un massimo di cinque minuti. Per interrompere l’attesa premi **Annulla**. Il cambio di profilo, la disattivazione del collegamento sulla TV o la revoca dell’abbinamento invalidano l’autorizzazione. Ogni nuova sincronizzazione richiede una nuova conferma. La funzione è disattivata nei profili bambini.

### Quali dati cambiano

| Dati | Regola applicata |
|---|---|
| Cronologia e ripresa | Per ogni titolo vale l’aggiornamento più recente, incluso lo stato visto e la rimozione da Continua. Il titolo in riproduzione sul dispositivo ricevente viene saltato. Mantieni data e ora corrette sui due dispositivi. |
| Film, episodi preferiti e serie seguite | I due elenchi si uniscono. I nuovi elementi importati conservano la data di salvataggio, quando disponibile. L’ordine personalizzato rimane locale. Un elemento rimosso da una sola parte può ricomparire se è ancora salvato sull’altra. |
| Raccolte | Si trasferiscono nome e criteri, compreso il testo eventualmente salvato nel filtro. Se il nome esiste già, ogni dispositivo mantiene la propria versione. Nella beta 14 si possono sincronizzare le raccolte riferite a una singola lista o a tutte le liste personali. Quelle che includono servizi online o una selezione di più liste specifiche restano sul dispositivo. |
| Dati locali | Profili, PIN, categorie consentite, cronologia delle ricerche, personalizzazione della home e titoli nascosti dal catalogo restano sul dispositivo. |

Il trasferimento usa la connessione locale cifrata del telecomando. Le corrispondenze si basano su impronte della lista e delle voci. La sincronizzazione non trasferisce file video, playlist, credenziali di accesso o indirizzi degli stream. I dati dei profili non vengono caricati su un servizio cloud.

### Se manca un titolo o la connessione si interrompe

Le voci mancanti o con più corrispondenze vengono saltate. Controlla le playlist attive, gli eventuali duplicati e la disponibilità degli episodi su entrambi i dispositivi. Se la TV ha cambiato indirizzo, riconnettila dal **Telecomando** sul telefono e ripeti la procedura.

Ogni scambio supporta fino a 15.000 voci e 6 MiB di dati per dispositivo. La cronologia ha un limite di 5.000 voci. L’importazione conserva i dati già presenti se lo spazio è esaurito. In caso di interruzione, uno dei dispositivi potrebbe avere già applicato le modifiche. Ripeti la sincronizzazione con gli stessi due profili per completarla.

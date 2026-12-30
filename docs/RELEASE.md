# Pubblicare una release Android

Il workflow [Release](../.github/workflows/release.yml) compila e firma l’APK, raccoglie i sorgenti corrispondenti e pubblica gli allegati nelle [release di GitHub](https://github.com/pjor94/LumeTV/releases).

Il [workflow del sito](../.github/workflows/website.yml) è separato dalla release Android. Al termine di una release riuscita ricostruisce le pagine usando i dati pubblici di GitHub e verifica gli allegati della stabile. Il download principale segue l’ultima stabile. L’archivio raccoglie le versioni precedenti e le anteprime pubblicate. Le bozze restano escluse.

La [guida del sito](../website/tools/README.md) descrive due opzioni indipendenti. La variabile di repository `LUME_PAGES_ENABLED=true` abilita la distribuzione su GitHub Pages. Con `LUME_README_ENABLED=true` il workflow può aggiornare il riquadro del download stabile nel README sul ramo predefinito. Lasciando entrambe le variabili disattivate, il workflow genera e verifica le pagine sul runner senza pubblicarle né modificare il README.

## Configurazione iniziale della firma

In **Settings → Secrets and variables → Actions → Secrets** del repository configura:

| Secret | Contenuto |
| --- | --- |
| `ANDROID_KEYSTORE_BASE64` | Keystore di release codificato in Base64, completo e senza intestazioni |
| `ANDROID_KEYSTORE_PASSWORD` | Password del keystore |
| `ANDROID_KEY_ALIAS` | Alias della chiave di firma |
| `ANDROID_KEY_PASSWORD` | Password della chiave |

Usa sempre la stessa chiave per consentire gli aggiornamenti delle APK già installate. Conserva una copia sicura del keystore e delle password fuori dal repository. La pipeline rifiuta il certificato Android Debug e si ferma prima della compilazione se manca un Secret.

Se non hai ancora una chiave di release, puoi crearla localmente con il `keytool` del JDK:

```sh
mkdir -p .signing
keytool -genkeypair -keystore .signing/lumetv-release.jks -storetype JKS \
  -alias lumetv -keyalg RSA -keysize 4096 -validity 10000 \
  -dname 'CN=Lume TV Release,O=Lume TV'
```

Il comando richiede le password in modo interattivo. Il certificato pubblico identifica soltanto il progetto con `CN=Lume TV Release, O=Lume TV`, senza nomi personali. `.signing/` e i keystore sono esclusi da Git. Per caricare il keystore senza stamparne il contenuto, con GitHub CLI autenticata:

```sh
base64 < .signing/lumetv-release.jks | gh secret set ANDROID_KEYSTORE_BASE64 --repo pjor94/LumeTV
gh secret set ANDROID_KEYSTORE_PASSWORD --repo pjor94/LumeTV
gh secret set ANDROID_KEY_ALIAS --repo pjor94/LumeTV
gh secret set ANDROID_KEY_PASSWORD --repo pjor94/LumeTV
```

Gli ultimi tre comandi chiedono il valore da salvare. Il token `GITHUB_TOKEN` usato per la pubblicazione è fornito automaticamente da GitHub Actions; non serve un PAT aggiuntivo.

Per abilitare il collegamento con AURA nelle release, imposta anche la variabile repository **Variables → `AURA_TRUSTED_CERTIFICATE_SHA256`** con il digest SHA-256 del certificato AURA, in esadecimale minuscolo senza separatori. Sono ammessi più digest separati da virgola. Non è una chiave privata. Senza questa variabile, la release mantiene il provider chiuso ai client, come descritto nel [contratto AURA](integration-aura.md).

## Preparare e avviare una versione

Per includere le informazioni online VOD, configura anche il repository secret **`TMDB_READ_ACCESS_TOKEN`**, con l’API Read Access Token del progetto TMDB. Il workflow lo passa alla build dell’APK; il valore resta escluso dai sorgenti distribuiti. Le build senza token usano i metadati delle playlist. Vedi [l’integrazione TMDB](tmdb.md).

1. Imposta `versionName` in `app/build.gradle.kts` e incrementa `versionCode` per ogni nuova versione da installare come aggiornamento.
2. Aggiungi in [CHANGELOG.md](../CHANGELOG.md) una sezione `## <versionName> · Titolo — AAAA-MM-GG` con le novità da includere nella release. L’archivio del sito può riutilizzare il titolo come riepilogo.
3. Esegui le verifiche indicate in [CONTRIBUTING.md](../CONTRIBUTING.md). Aggiungi a Git tutti i nuovi sorgenti e documenti, poi committa e pubblica le modifiche.
4. Per pubblicare, assegna alla variabile di shell `VERSIONE` il nuovo valore di `versionName` senza la `v` iniziale. Verifica che il commit corrente sia quello da distribuire e che il tag `v<versionName>` sia nuovo. I comandi seguenti creano il tag e lo inviano a GitHub.

```sh
git tag -a "v${VERSIONE:?Imposta VERSIONE con il nuovo versionName}" -m "Lume TV $VERSIONE" &&
  git push origin "refs/tags/v$VERSIONE"
```

Il push avvia la pipeline. In alternativa, dopo che il workflow è presente sul ramo predefinito, apri **Actions → Release → Run workflow** e inserisci il nome di un tag esistente. Il checkout usa quel tag; non viene pubblicato lo stato corrente di un altro ramo. Per pubblicare le modifiche nuove, il tag deve includerle.

Tag, `versionName`, commit e changelog devono corrispondere. Usa versioni numeriche come `0.3.1`: vengono pubblicate come normali release GitHub e indicate come Latest, anche nella serie `0.x`. Un suffisso come `-beta.1` indica una prerelease. Il workflow la pubblica con `prerelease=true` e `--latest=false`. Assegna un nuovo `versionCode` a ogni beta e un codice ancora più alto alla stabile successiva, così anche chi ha provato la beta potrà aggiornarsi.

## Verifiche e allegati

Prima della pubblicazione la pipeline:

1. Controlla tag, versione, changelog, checkout pulito e presenza dei Secrets.
2. Esegue i controlli del catalogo, i test Python/JVM e Android Lint.
3. Compila l’APK ottimizzata non debuggabile e registra le dipendenze effettivamente usate.
4. Verifica licenze, avvisi e checksum delle dipendenze rispetto a `third_party/sources.lock.json`, poi scarica i sorgenti corrispondenti.
5. Firma l’APK con il keystore temporaneo, verifica firma, package e versione e rimuove la copia temporanea della chiave.
6. Verifica che gli avvisi nell’APK coincidano con i sorgenti e prepara il pacchetto completo, i metadati dell’aggiornatore e i checksum.

Il job di compilazione ha permessi di sola lettura. Solo il job di pubblicazione riceve `contents: write`; crea prima una bozza, carica tutti gli allegati e infine la rende pubblica:

- `LumeTV-<versione>.apk`: un’unica APK firmata, installabile su smartphone Android, Android TV e Google TV, con l’interfaccia selezionata in base al dispositivo.
- `LumeTV-<versione>-source.zip`: sorgenti dell’app e delle dipendenze verificate, con licenze e manifest dei checksum.
- `SIGNING-CERTIFICATE.txt`: impronta SHA-256 del certificato pubblico di firma.
- `update.json`: metadati per l’aggiornatore integrato, con schema, application ID, versionName/versionCode, minSdk, indicatore pre-release, nome, dimensione e SHA-256 dell’APK.
- `SHA256SUMS`: checksum dei quattro allegati precedenti.

Le note provengono dalla sezione della versione in `CHANGELOG.md` e mantengono il credito WorldLiveTV. Una release già pubblicata non viene sovrascritta: per modificarne l’APK crea una nuova versione. In caso di errore durante il caricamento, il workflow può riprendere una bozza rimasta incompleta. Gli allegati intermedi sono conservati come artefatti per 7 giorni; i report di verifica per 14 giorni. Gli allegati delle release restano disponibili senza quella scadenza.

Prima di distribuire il pacchetto, controlla anche i file nuovi inclusi nella preparazione locale e i contenuti dell'APK, dell'archivio sorgenti e delle note. Liste personali, relativi URL, token, chiavi reali, snapshot privati, log del telefono e allegati delle segnalazioni restano fuori dai file pubblicabili. `analysis/`, `.signing/`, gli output di compilazione e i database locali sono esclusi dal pacchetto; il generatore rifiuta analisi e keystore aggiunti per errore ai file tracciati. Gli esempi di compatibilità devono usare domini e credenziali sintetici. I sorgenti upstream allegati vengono verificati mediante i checksum del lock.

L’app interroga l’elenco delle release pubblicate, esclude le bozze e legge `update.json` dagli allegati. Dalla 0.14.1 include le prerelease solo per chi ha attivato **Partecipa al programma beta**. Un tag con suffisso pubblicato erroneamente come stabile viene ignorato. Le prerelease restano scaricabili manualmente su GitHub. La pubblicazione controlla che i metadati coincidano con la configurazione Android e con l’APK preparata. Il confronto sul dispositivo usa `versionCode`: incrementalo sempre, anche rispetto a una build installata localmente per i test. I metadati non sono una fonte di fiducia per la firma: l’app confronta il certificato dell’APK con quello già installato e Android verifica la firma durante l’installazione. Le build con firma differente vengono rifiutate.

Su Android 9 e 10, le versioni fino alla 0.6.0 possono mostrare un falso errore di firma perché non richiedono tutti i flag necessari per leggere i certificati dell’APK. Per questi dispositivi, la prima release contenente la correzione va installata manualmente sopra quella esistente, usando l’APK ufficiale firmata con la stessa chiave. Non occorre disinstallare l’app; preferiti e impostazioni vengono conservati. Dopo questo passaggio gli aggiornamenti dall’app possono usare il controllo corretto.

Non sostituire gli allegati di una release già pubblicata per aggiungere il supporto agli aggiornamenti: pubblica una nuova versione completa. Le vecchie release senza `update.json` vengono ignorate dall’aggiornatore. La prima versione che lo contiene richiede un’installazione manuale; il controllo avviene poi all’avvio, se sono trascorsi almeno 30 minuti dall’ultimo controllo riuscito, e ogni 30 minuti durante l’uso. Il popup di disponibilità viene mostrato soltanto nel catalogo, una volta per versione a ogni avvio; il rinvio sopravvive a standby, ricreazione della schermata e cambio di interfaccia. Gli errori impongono un’attesa di un’ora; le pause indicate da GitHub vengono conservate e rispettate anche dai controlli manuali. Questa implementazione apre l’installer di sistema e richiede la conferma dell’utente, senza installazioni silenziose o controlli in standby.

## CI ordinaria e catalogo

Il workflow [Android](../.github/workflows/android.yml), eseguito su push, pull request e avvio manuale, continua a verificare test, Lint e compilazioni debug/release senza usare le chiavi. Conserva gli archivi sorgente `LumeTV-source-<commit>` e i report `verification-<commit>` per 14 giorni.

Il workflow [Refresh bundled catalogue](../.github/workflows/catalog.yml) aggiorna la sola copia iniziale della playlist e non crea release. Mantieni attive le Issues per ricevere le richieste di rimozione attraverso il modulo dedicato.

## Preparare un archivio completo localmente

Con JDK 17 e Android SDK 36 configurati:

```sh
./gradlew :app:writeReleaseDependencies --no-daemon
python3 tools/dependency_sources.py fetch --report app/build/reports/release-dependencies.json
python3 tools/package_source.py
```

L’archivio viene scritto in `dist/`. Contiene i sorgenti delle dipendenze in `third_party/sources/` e `SOURCE-MANIFEST.sha256` per verificare i file estratti. Revisioni, versioni e checksum sono in `third_party/sources.lock.json`; i dettagli sono in [third_party/README.md](../third_party/README.md).

L’archivio usa i file tracciati da Git e tiene conto delle cancellazioni locali. Per preparare un’esportazione prima del commit, `--include-untracked` aggiunge solo i nuovi file ammessi dalle regole di [package_source.py](../tools/package_source.py). I file nuovi sotto `website/` entrano nell’archivio quando sono tracciati da Git. I file ignorati e non tracciati restano esclusi. L’esportazione non contiene cronologia Git, chiavi o APK.

## Preparare gli allegati prima del commit

Puoi preparare anche gli allegati completi senza modificare l’indice Git, creare commit o tag, fare push o pubblicare una release. Imposta versione e changelog, completa i controlli e raccogli le dipendenze come sopra. Con le quattro variabili di firma disponibili nell’ambiente e `ANDROID_HOME` impostata sull’SDK:

```sh
./gradlew :core:test :app:testDebugUnitTest :app:lintDebug :app:assembleDebug :app:assembleRelease :app:writeReleaseDependencies --no-daemon
python3 tools/dependency_sources.py fetch --report app/build/reports/release-dependencies.json
python3 tools/release.py sign --sdk "$ANDROID_HOME" --output-dir dist/preparazione
python3 tools/release.py prepare --include-untracked --output-dir dist/preparazione
```

La cartella `dist/preparazione/` contiene APK firmata, sorgenti corrispondenti, certificato pubblico, `update.json`, checksum e note estratte dal changelog. In `release.py` solo `prepare` accetta `--include-untracked`, con gli stessi criteri descritti per l’archivio sorgenti.

Questi sono artefatti di preparazione dal workspace. Dopo il commit, il tag deve identificare gli stessi sorgenti e GitHub Actions deve ricompilare e verificare la release da quel tag. I controlli di pubblicazione restano invariati: tag corrispondente, checkout pulito e nessun sorgente non incluso in Git.

La compilazione locale `:app:assembleRelease` continua a produrre un’APK non firmata. Puoi firmarla con una tua chiave o compilare `:app:assembleDebug` per una build di sviluppo installabile; passando a un certificato diverso, Android può richiedere la disinstallazione della versione precedente. Chi ridistribuisce una propria APK deve fornire i sorgenti corrispondenti, comprese le dipendenze richieste dalle licenze. Non è promessa una riproducibilità bit per bit dell’APK.

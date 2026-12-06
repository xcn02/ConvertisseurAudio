# Convertisseur 0.12.2 ARM64 — reprise propre sur base V0.11.1

VersionCode 23 (`0.12.2`), même `applicationId` (`fr.local.convertisseuraudio`) et même workflow de signature GitHub Actions.

## Base graphique V0.11.1 préservée
- Toutes les ressources (`app/src/main/res/**`) et les méthodes d'interface critiques de la V0.11.1 (`showFiles`, `trimFile`, `improveFile`, `processFile`, `inlineNotes`, `audioHeader`, `card`, `cardAdd`, `field`, `controlRow`, `labeledControl`, `previewProcessed` hormis le paramètre de suffixe `Montage`/`Traité`) sont conservées à l'identique.
- **Correction graphique** : la transcription est sortie du lecteur (`showPlayer`) et ouverte depuis **`⋮ > Transcription`** dans un dialogue plein écran utilisant le thème natif de l'application (`AppTheme` / `AppThemeDark`), évitant tout encadrement système ou modification de géométrie du lecteur.
- Si aucune transcription n'existe encore, la fenêtre propose directement **Transcrire** et **Réglages des moteurs**, plus un bouton **Copier** dans le lecteur de transcription.

## Fonctions V0.12.0 & V0.12.1 réimplémentées
- **Décodage commun (`PcmDecoder.kt`)** : décodage séquentiel `MediaExtractor`/`MediaCodec`, downmix mono, double filtre passe-bas 6500 Hz et intégration à 16 kHz.
- **Whisper local (`whisper.cpp` 1.7.6)** : modèles Tiny / Base / Small Q5_1 + Silero VAD v5.1.2 vérifiés SHA-256, blocs de 30 s avec coupure calme, seuil VAD 0,50, signalement des segments incertains (`⚠`).
- **Sherpa-ONNX local** : Zipformer français INT8 (~130 Mo, runtime 1.12.20 récupéré via `scripts/fetch-sherpa.sh`), blocs de 20 s, poids vérifiés SHA-256 et validation `tokens.txt`.
- **Groq (`whisper-large-v3` / `whisper-large-v3-turbo`)** : blocs WAV mono ≤ 120 s, compteur local roulant 2 h/h et 8 h/24 h, arrêt sans relance sur HTTP 429.
- **Gemini (`gemini-3.5-transcribe`)** : envoi temporaire via Files API + Interactions `v1beta` (`store=false`, `verbatim`, timestamps de mots regroupés en passages, tolérance `steps`/`outputs`), blocs ≤ 45 s, suppression du fichier temporaire en `finally`, test d'accès sans audio, diagnostic HTTP masquant clé et URL.
- **Clés API chiffrées** : Android Keystore AES-GCM (`CloudKeys`), exclues des sauvegardes.
- **Bibliothèque, nommage et sauvegarde durable** : format compact `dd-MM-yy_HHhmm` et suffixes `_MontageN`/`_TraitéN`, découverte en arrière-plan des fichiers non indexés (`AudioStorage.unindexed`), SQLite v2 en mode WAL avec historique des transcriptions, snapshot privé atomique + double sauvegarde JSON alternée facultative (`DurableMetadata`).

## Compilation
1. Déposer ces fichiers sur GitHub (ou exécuter `bash scripts/fetch-sherpa.sh` en local avant `./gradlew :app:assembleRelease`).
2. Lancer le workflow **Build Signed Release APK** dans GitHub Actions pour générer `Convertisseur-v0.12.2-arm64.apk`.

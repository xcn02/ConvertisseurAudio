# Convertisseur 0.12.2 ARM64 — reconstruction depuis V0.11.1

VersionCode 23, même applicationId et même signature de mise à jour. Sources de test, pas d'APK compilé. Aucun effacement de la base ni des enregistrements à l'installation prévu. Conserver une sauvegarde indépendante des données avant installation.

## Base et interface

L'archive originale `Convertisseur_v0.11.1_ARM64_sources.zip` a été extraite dans un nouveau projet. Les fichiers V12 nécessaires aux quatre moteurs, à la sauvegarde et au nommage ont été transférés séparément. `MainActivity.kt` provient de la V11.1 avec des ajouts ciblés. Tous les fichiers de ressources de la V11.1 sont identiques octet pour octet. `showFiles`, `trimFile`, `improveFile`, `processFile`, `inlineNotes`, `audioHeader`, `card`, `cardAdd`, `field`, `controlRow`, `labeledControl` sont identiques. `previewProcessed` ne diffère que par l'argument de nommage compact Montage/Traité. Voir `scripts/check-v0111-ui.py` pour reproduire le contrôle à partir du ZIP V11.1.

- Lecteur : notes, forme d'onde, marqueurs et commandes d'origine conservés. La transcription est accessible via le menu ⋮ > Transcription, dans une fenêtre indépendante avec lecture/pause, accès aux passages par horodatage, recherche, correction, versions et export TXT/SRT/VTT. Elle ne modifie plus la géométrie du lecteur ni ne charge l'historique lors de chaque ouverture du lecteur.
- Bibliothèque : `showFiles()` est strictement celui de la V11.1. La découverte des fichiers non indexés est lancée en arrière-plan à l'entrée depuis l'enregistreur, sans reconstruire la liste lorsque le scan se termine. Un fichier nouvellement indexé est visible à la prochaine ouverture. L'autorisation Android reste requise pour les fichiers appartenant à d'autres applications.
- La sauvegarde des métadonnées hors SQLite et l'historique des transcriptions V12 restent présents. Les copies automatiques passent par un thread de priorité arrière-plan, les positions de lecture inchangées ne déclenchent plus une sauvegarde, et SQLite utilise WAL pour réduire les conflits lecture/écriture. La restauration hors SQLite n'est pas testée sur téléphone.
- Whisper et Sherpa restent locaux. Groq et Gemini restent optionnels, avec accord explicite avant transmission et clés chiffrées Android Keystore. Whisper et Sherpa ont les mêmes réglages et algorithmes que V12.1. Le quota local Groq est conservé. Pas de changement des fichiers audio d'origine.

## Gemini : HTTP 400

Le code V12.1 masquait le détail du fournisseur. Sans le corps de la réponse réelle, impossible d'identifier la cause exacte. V12.2 suit le flux REST documenté par Google : envoi temporaire Files API (WAV mono 16 kHz), référence `type: file` et `file_uri` à `gemini-3.5-transcribe` via `/v1beta/interactions`, `store: false`, mode verbatim, timestamps de mots. La suppression du fichier temporaire est demandée après chaque bloc dans un bloc `finally` quand son identifiant est connu, même en cas d'erreur. Une interruption réseau peut empêcher de connaître l'identifiant ou de confirmer la suppression : les fichiers Files API expirent habituellement après 48 h. Le dialogue de consentement précise cette transmission temporaire. Pas d'envoi automatique, pas de bascule ni de relance payante.

Les blocs Gemini sont limités à 45 secondes (Groq : 120 s inchangé), afin de réduire le risque de sortie tronquée ; cela augmente le nombre de requêtes. Le diagnostic indique maintenant l'étape, le code HTTP et le message du fournisseur, en masquant la clé, les URL et les longues chaînes. Réglages audio > Transcription > Vérifier l'accès à Gemini (sans audio) : lecture des informations du modèle via GET, sans enregistrement transmis. Ce test ne certifie pas la disponibilité de la transcription ni la gratuité du compte. Le fournisseur peut encore refuser la requête ; les erreurs détaillées permettront le diagnostic. Pas de test réel du service sans clé de test.

Références : https://ai.google.dev/gemini-api/docs/transcribe ; https://ai.google.dev/gemini-api/docs/file-input-methods ; https://ai.google.dev/api/interactions .

## Validation

- Comparaison de 12 méthodes critiques : 11 identiques, 1 avec la seule exception de nommage documentée. Ressources identiques.
- 21 fichiers Kotlin/Kotlin DSL : 0 erreur syntaxique PSI.
- 18 assertions JVM : structure de la requête Gemini, regroupement des timestamps, refus des réponses incomplètes, masquage d'erreur, noms et collisions. Code CloudTranscriber et RecordingNames testés avec doubles Android/JSON ; ce n'est pas un test de l'API ni du runtime Android.
- Workflow signé : version 0.12.2, mêmes secrets JKS. Dépendances natives Whisper/RNNoise et Sherpa à télécharger lors de la compilation comme en V12.1.
- Pas de SDK/NDK Android dans cet environnement : compilation complète, rendu et test réel sur Oppo A53s non effectués. Ne pas considérer les corrections comme validées en exécution. Priorité des tests : bibliothèque, montage, traitement, retour au lecteur, vérification Gemini, puis transcription d'un court extrait. En cas de HTTP 400, copier le nouveau message exact (jamais la clé API).

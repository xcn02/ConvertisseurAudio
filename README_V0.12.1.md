# Convertisseur 0.12.1 ARM64 — sources de test
VersionCode 22, mise à niveau de 0.11.1 (20) ou 0.12.0 (21). Le projet reprend l'archive V0.12.0 issue de V0.11.1, avec comparaison des sources. Aucun fichier de V0.11.1 supprimé. Les fonctions inlineNotes, improveFile, trimFile et processFile sont identiques à V0.11.1 ; previewProcessed conserve son interface, avec seulement le nommage V12 des copies. Les réglages, le lecteur, RNNoise et le workflow de signature restent présents. La régression visuelle rapportée ne peut pas être confirmée sans test sur téléphone.

## Moteurs
Réglages audio > Transcription · moteurs et langue. Le lecteur propose les moteurs installés/configurés. Local prioritaire, aucune transmission sans action et confirmation explicites.

- Whisper local : modèles Tiny/Base/Small Q5_1 et Silero VAD existants. Blocs de 30 secondes au lieu de 90, seuil VAD 0,50, durée de parole minimale 150 ms, sans réinjection des phrases reconnues. Décodage PCM commun, deux étages passe-bas avant sous-échantillonnage et intégration à 16 kHz. Indicateur d'incertitude basé sur probabilités du modèle, suppression des segments avec indices conjoints très forts de silence et faible confiance. Ces heuristiques ne constituent pas une garantie de précision et peuvent supprimer de la parole faible.
- Sherpa-ONNX : Zipformer français INT8 (environ 130 Mo), runtime 1.12.20. Modèle téléchargeable, trois poids vérifiés SHA-256, vocabulaire téléchargé à révision épinglée et structure validée. Blocs de 20 s avec recherche d'une coupure calme ; timestamps de tokens, fin de passage estimée. Modèle expérimental, pas de promesse de ponctuation ou précision supérieure.
- Groq : whisper-large-v3 et whisper-large-v3-turbo, endpoint officiel /openai/v1/audio/transcriptions, verbose_json et timestamps de segments. Audio mono WAV par blocs jusqu'à 120 secondes, avec offsets cumulés. Compteur local roulant commun aux deux modèles : 2 h/heure, 8 h/24 h (plafond conservateur, pas une mesure du quota fournisseur). Erreur 429 arrête le travail, aucune relance ni bascule payante automatique. Clé personnelle obligatoire ; l'application ne peut pas savoir si le compte est payant.
- Gemini : gemini-3.5-transcribe, API Interactions v1beta, audio inline base64, mode verbatim, timestamps de mots regroupés en passages, store=false. Expérimental : disponibilité, réponse réelle et gratuité du compte en France à valider. La clé doit être personnelle ; utiliser exclusivement un projet non facturé pour éviter des frais. La confidentialité côté serveur dépend des conditions du fournisseur, même avec store=false.
- Clés API chiffrées AES-GCM par Android Keystore, hors sauvegardes. Aucun secret ajouté à l'archive. Les audios cloud sont transmis seulement après confirmation, en blocs, jamais de microphone en direct. Les requêtes échouées ne sont pas automatiquement rejouées. Les résultats sont sauvegardés seulement après succès complet ; pas de reprise intermédiaire.
- L'historique conserve chaque transcription précédente (y compris les corrections) ; sélection via Versions. Recherche, suivi du lecteur, correction par appui long, exports TXT/SRT/VTT restent présents. Les segments de faible confiance sont signalés pour Whisper/Groq ; ce signal n'est pas une probabilité d'exactitude calibrée.

## Bibliothèque et sauvegarde
Le répertoire public Music/Convertisseur/Recordings est toujours interrogé via MediaStore, sans dépendance de la liste à SQLite. La découverte des fichiers non indexés est conservée. Autoriser l'accès audio Android. Nommage V12 conservé. Snapshot JSON privé atomique en dehors de SQLite, actualisé avec un délai de 1,2 s après modification. Restauration au redémarrage si fichier library.db absent ; les audios doivent rester accessibles. Les deux sauvegardes JSON externes alternées facultatives restent disponibles via Réglages audio > Configurer la sauvegarde durable ; elles sont en clair. Le snapshot privé ne survit pas à une désinstallation ou un effacement de toutes les données Android. Sauvegarder sur un dossier local externe pour ces scénarios ; réautoriser l'accès après réinstallation. Association par nom et taille uniques, limites Android de propriété/permission et changements de noms externes inchangés.

## Compilation
GitHub Actions conserve les quatre secrets JKS. Script scripts/fetch-sherpa.sh récupère l'AAR épinglé (SHA-256 vérifié) et conserve ARM64. Pour un build local, exécuter ce script avant gradle :app:assembleRelease. CMake télécharge whisper.cpp 1.7.6 et RNNoise comme précédemment. Aucun modèle dans l'APK ; aucun binaire AAR embarqué dans ce ZIP de sources. L'environnement de développement n'a pas d'Android SDK/NDK ni accès réseau pour ces téléchargements : pas de compilation Android/native complète ni d'essai réel des fournisseurs ou moteurs.

## Vérification réalisée
- 21 fichiers Kotlin/Kotlin DSL analysés syntaxiquement, 0 erreur PSI.
- 9 assertions de nommage exécutées sur JVM (avec stubs Context/AudioStorage).
- Aucun fichier de l'archive V0.11.1 manquant ; méthodes d'édition et notes comparées comme ci-dessus.
- Manifeste XML, workflow YAML, script bash et intégrité ZIP vérifiés.
- À tester sur Oppo A53s : lancement ARM64, installation AAR et modèles, enregistreur, traitement RNNoise et montage, lecture/notes, récupération SQLite, 4 moteurs sur un même extrait de référence français, silences, horodatage, quota et annulation. Aucun score de précision ni performance mesurée. Garder l'application ouverte pendant les tâches longues. Les limitations historiques (traitement mono, sélection unique par opération, récupération M4A interrompu) restent présentes.

## Références techniques
https://console.groq.com/docs/speech-to-text
https://console.groq.com/docs/rate-limits
https://ai.google.dev/gemini-api/docs/transcribe
https://k2-fsa.github.io/sherpa/onnx/android/apk.html
https://huggingface.co/shaojieli/sherpa-onnx-streaming-zipformer-fr-2023-04-14

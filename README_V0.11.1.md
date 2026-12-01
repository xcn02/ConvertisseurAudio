# Convertisseur 0.11.1 — ARM64
Base : V0.11.0 testée par l'utilisateur. VersionCode 20, même applicationId et workflow de signature.

- Notes éditables directement sous la barre de lecture, repliables avec mémorisation globale du dernier état. Défilement du champ, commandes de lecture en bas. Aucune écriture à chaque caractère : sauvegarde si modifiées au changement d'écran, au repli, avant montage/renommage/suppression, au passage en arrière-plan. Risque de perte des modifications en cas d'arrêt brutal avant sauvegarde.
- Nouveaux enregistrements : `30-11-2026_09h41`, puis `_1`, `_2` si le nom existe. Les anciens fichiers restent inchangés.
- Copies après montage ou traitement : préécoute existante, panneau de nommage en bas, nom suggéré sélectionné, validation des noms et des collisions, annulation revenant à la préécoute sans supprimer le résultat temporaire. Suffixe numérique disponible le plus bas ; une terminaison `_nombre` est interprétée comme suffixe de copie. L'original est conservé. Un ancien nom automatique est raccourci dans la suggestion de copie.
- Aucun changement des formats audio, de RNNoise, de la transcription (reportée), du stockage existant ni des mécanismes de capture.
- Vérification : analyse syntaxique PSI des 12 fichiers Kotlin, tests JVM de la logique de nommage avec stubs de stockage, lecture YAML et XML. Pas de SDK Android dans l'environnement : compilation Gradle et essai réel du clavier, du panneau de nommage, de SQLite et des collisions MediaStore à effectuer sur appareil. Limites antérieures de la V0.11.0 inchangées.

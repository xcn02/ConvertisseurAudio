# Convertisseur 0.11.1 ARM64 — refonte interface (sources de test)

VersionCode 20. Base : 0.11.0 ARM64 test. Identifiant, architecture, RNNoise et workflow de signature JKS conservés.

- Bibliothèque : filtres compacts, tri, import, actions en panneau personnalisé, recherche et dossier intégrés, indications note/dossier.
- Lecteur : notes accessibles directement, formulaires de renommage fichier/marqueur, panneau de vitesse.
- Notes : page dédiée avec saisie multiligne, sauvegarde en quittant ou via la coche, possibilité d'annuler.
- Montage : commandes début/fin compactes, lecture circulaire et actions conserver/supprimer. Une action produit un fichier de travail temporaire et affiche immédiatement son lecteur sur le même écran fonctionnel. Retour à la sélection initiale possible. Enregistrement explicite d'une copie, ou abandon.
- Traitement : profils existants et RNNoise, contrôles personnalisés mémorisés, résultat et réglages sur une même page, A/B avec position de lecture synchronisée, nouvelle application depuis l'original. Les marqueurs et métadonnées sont copiés à l'enregistrement.
- Progression intégrée et annulation du calcul.

Contrôles : analyse syntaxique de 14 fichiers Kotlin/KTS et lecture YAML réussies, archive vérifiée. Pas de SDK Android/NDK disponible dans cet environnement : compilation Android et rendu sur téléphone non testés. Les formulaires utilisent encore les widgets standard pour la saisie et les curseurs, habillés par l'application. Les réglages historiques de l'enregistreur et du convertisseur ne font pas l'objet d'une refonte complète ici.

Limites héritées : une sélection par montage ; mono pour traitement ; récupération M4A interrompu non finalisée ; Whisper prévu pour une version ultérieure. Annulation de corbeille MediaStore uniquement. Aucune modification du moteur de capture.

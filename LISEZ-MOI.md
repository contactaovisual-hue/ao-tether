# AO Tether (version 1)

Appli Android privée : tu branches le Sony A7 III au téléphone en USB-C, elle copie
les photos pas encore importées.

- JPEG → Images / AO_Tether (visible dans la galerie)
- RAW (.ARW) → Téléchargements / AO_Tether
- Un historique évite de recopier deux fois la même photo.
- L'appli demande le code, le schéma ou l'empreinte du téléphone à l'ouverture
  (et après 1 minute en arrière-plan). Sans verrouillage d'écran, elle refuse de s'ouvrir.

## Réglage du boîtier
Menu → Configuration → Connexion USB → **MTP**
(en mode MTP le boîtier ne prend pas de photo tant que le câble est branché : tu shootes,
puis tu branches et tu importes.)

## Installer l'appli (2 options)

### A. Avec Android Studio (PC)
1. Installer Android Studio, puis « Open » sur ce dossier.
2. Attendre la synchronisation Gradle.
3. Activer le débogage USB sur le téléphone, le brancher au PC, bouton ▶ Run.
   Ou : Build → Build APK(s), puis copier `app-debug.apk` sur le téléphone et l'ouvrir.

### B. Sans rien installer sur le PC (GitHub)
1. Créer un dépôt GitHub privé et y envoyer ce dossier.
2. Onglet Actions → « Build APK » → télécharger l'artefact `AOTether-debug-apk`.
3. Copier l'APK sur le téléphone et l'ouvrir (autoriser « sources inconnues »).

## Utilisation
1. Brancher le boîtier : l'appli propose de s'ouvrir.
2. Autoriser l'accès USB.
3. L'import démarre tout seul ; sinon bouton « Importer les nouvelles photos ».

## Étapes suivantes possibles
- Vrai tethering (photo envoyée au déclenchement) via le mode PC Remote de Sony.
- Aperçu des photos dans l'appli, tri, notation, étoiles.
- Envoi automatique vers le PC ou une galerie client.

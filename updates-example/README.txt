Upload this kind of folder to the address in QP_UPDATE_URL:
  latest.json        what is newest (relative URLs)
  latest.json.sig    signature of latest.json made with your private key
  web-<version>.zip  the extension files (code update)
  queue-poster-<version>.apk   (optional) a new app
make-release.mjs writes all of them into dist/. This folder only shows the shape of latest.json.

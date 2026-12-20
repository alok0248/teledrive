// electron-builder config for the PUBLIC build.
// Same code, but the embedded Telegram app key (src/chave-api.dat) is left out, so whoever
// installs it must paste their own api_id/api_hash in Options.
// A different productName, appId and artifact name means the personal and public builds can be
// installed side by side without sharing folders, shortcuts, settings or the data profile.
const pkg = require('../package.json');
const base = pkg.build;

module.exports = {
  ...base,
  appId: 'com.teledrive.app.public',
  // baked into the packaged package.json; main.js uses it to pick a separate data folder
  extraMetadata: { variant: 'public' },
  productName: 'TeleDrive Public',
  files: [
    ...base.files,
    '!src/chave-api.dat',
    '!src/api_pass.txt',
  ],
  nsis: {
    ...base.nsis,
    shortcutName: 'TeleDrive Public',
    artifactName: 'TeleDrive-Public-${version}-setup.${ext}',
  },
  portable: {
    ...base.portable,
    artifactName: 'TeleDrive-Public-${version}-portable.${ext}',
  },
  directories: {
    ...base.directories,
    output: 'dist-public',
  },
};

// electron-builder config for the PUBLIC build.
// Same code, but the embedded Telegram app key (src/chave-api.dat) is left out, so whoever
// installs it must paste their own api_id/api_hash in Options.
const pkg = require('../package.json');
const base = pkg.build;

module.exports = {
  ...base,
  appId: 'com.teledrive.app',
  // baked into the packaged package.json; main.js uses it to pick a separate data folder
  extraMetadata: { variant: 'public' },
  productName: 'TeleDrive',
  files: [
    ...base.files,
    '!src/chave-api.dat',
    '!src/api_pass.txt',
  ],
  nsis: {
    ...base.nsis,
    shortcutName: 'TeleDrive',
    artifactName: 'TeleDrive-${version}-setup.${ext}',
  },
  portable: {
    ...base.portable,
    artifactName: 'TeleDrive-${version}-portable.${ext}',
  },
  directories: {
    ...base.directories,
    output: 'dist-public',
  },
};

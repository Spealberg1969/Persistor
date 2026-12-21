# F-Droid distribution

## License review

- MozJPEG JNI is distributed under the IJG License, Modified BSD 3-Clause, and zlib License, as documented in its vendored `LICENSE.md` and `README.ijg`. These are free/open-source licenses; keep the accompanying notices when distributing the app.
- OpenCV Android `5.1.0` is published under Apache License 2.0, according to its Maven POM and the upstream license page. Apache 2.0 is a FLOSS license.
- Neither dependency needs replacement for F-Droid on license grounds. Retain the third-party notices and verify that the exact source and binary components used continue to match their declared licenses.

## Build and publish a private repository

1. Install `fdroidserver` and create an empty repository directory, then run `fdroid init` from that directory.
2. Keep the repository signing key separate from the app's Android release key. Configure `repo_url`, `repo_name`, `repo_keyalias`, `keystore`, `keystorepass`, and `keypass` in `config.py`; protect the keystore and its passwords and do not commit them.
3. Build the release APK from the tagged source and copy `app/build/outputs/apk/release/app-release.apk` into the repository's `repo/` directory. Do not modify the APK after signing.
4. Put the app metadata in `metadata/com.persistor.yml`, then run `fdroid update` to generate and sign the repository index.
5. Host the generated repository directory over HTTPS. In F-Droid, add the repository URL (ending in `/repo`) and verify that the app installs and updates.
6. For later releases, place the newly built APK in `repo/` and run `fdroid update` again. Back up both the app signing key and repository key offline; losing either prevents continuity for its corresponding updates.

The local build reads the ignored `keystore.properties` file to sign release APKs. Without that local-only file, the release variant remains unsigned, which lets F-Droid build from source and sign the resulting APK with its own key.

## Official F-Droid

Before submitting a merge request to `fdroiddata`, publish a `v0.6.3` tag that points to the source containing `versionCode 21`, then confirm the recipe builds reproducibly on F-Droid's build server. Submit `metadata/com.persistor.yml` upstream and address any build, anti-feature, or metadata review feedback. The `commit: v0.6.3` entry in this checkout is a placeholder until that tag is published.

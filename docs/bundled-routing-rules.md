# Built-in China routing rules

The Android asset `routing-default/` ships the five China providers from the validated TrashVPN Rules snapshot
`a33153b26d1164fb1d9a89c8a334241a28652442274226d9c3c4cd2f78d903c8` (rules builder `8b4a91e`).
The original manifest preserves input references, sizes and SHA-256 digests. Only the files listed under
`countries.cn.providers` are bundled. Read the asset's `NOTICE.md`, `LICENSE` and `licenses/` for attribution and licenses.

To refresh it, build and smoke-test a new snapshot using the [TrashVPN Rules source](https://github.com/FuckGFWall/trashvpn-rules/tree/main).
Copy the five China providers, the manifest and the attribution files together, then run the Android
`RoutingDeviceTest` to verify both the packaged hashes and native loading. A downloaded replacement only
supersedes the built-in set for China; other countries never use the packaged China rules.

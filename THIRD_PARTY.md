# Native VPN engine

Lizercool embeds the official Android binary of libXray v26.11.9.
The wrapper is MIT-licensed and contains Xray-core v26.11.9, licensed under MPL-2.0.
The upstream release archive and corresponding source are available at:

- https://github.com/XTLS/libXray/releases/tag/v26.11.9
- https://github.com/XTLS/Xray-core/tree/v26.11.9

The upstream binary is packaged unmodified. License texts are included under assets/licenses.

# Russian domain routing

Lizercool uses all 11 suffixes from V2Fly's `tld-ru` list and selected domains
from `yandex`, `dzen`, `wildberries`, `ozon`, `mailru-group`, `vk`,
`avito`, `2gis` and `category-gov-ru` in `RoutePolicy.java`. The source snapshot
`f3813aaebe12433cbbe0489cdc0fdec72e677aa7` is available under the MIT License.

- https://github.com/v2fly/domain-list-community/tree/f3813aaebe12433cbbe0489cdc0fdec72e677aa7/data
- https://github.com/v2fly/domain-list-community/releases/tag/20261202092231

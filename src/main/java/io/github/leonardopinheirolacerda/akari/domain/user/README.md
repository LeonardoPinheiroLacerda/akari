# Domínio `user`

## Objetivo do módulo

Perfis de usuário, o histórico de visualização de cada um e a lista de títulos. Tag `User` do
contrato, API `/v1/users`.

## Responsabilidade principal

- Cadastrar e listar os perfis. Um perfil tem só nome: não há senha, login nem token, e o
  `userId` vai no path, na query ou no corpo das rotas que precisam dele.
- Guardar, por usuário e arquivo de vídeo, onde o usuário parou e se já assistiu, a partir do
  heartbeat das sessões de playback ou da marcação manual pela TV.
- Guardar os títulos (animes) que o usuário adicionou à lista dele.
- Montar os últimos assistidos do usuário, pra fila "Continuar assistindo": um item por anime,
  com o último arquivo visto.

## Funcionalidades existentes

- `GET /v1/users` — lista os perfis, por `id`.
- `POST /v1/users` — cadastra um perfil (`name` obrigatório, não vazio).
- `DELETE /v1/users/{userId}` — remove o perfil e tudo o que é dele (histórico e lista de
  títulos, em cascata no banco); `404` se o usuário não existir. Uma sessão de playback em
  andamento não é interrompida: fica sem usuário, para de gravar progresso e expira pela
  varredura normal do `playback`.
- `GET /v1/users/{userId}/watchlist` — lista de títulos paginada, do adicionado mais
  recentemente pro mais antigo, como `AnimeBindingSummaryPage` (mesmo card das smart lists).
- `POST /v1/users/{userId}/watchlist` — adiciona um anime à lista. Idempotente: adicionar um
  título que já está na lista responde `204` sem fazer nada.
- `DELETE /v1/users/{userId}/watchlist/{anilistId}` — remove um anime da lista. Idempotente:
  remover um título que não está na lista (ou um `anilistId` que nem existe) responde `204`;
  `404` só se o usuário não existir.
- `GET /v1/users/{userId}/history` — últimos assistidos paginados, pra fila "Continuar
  assistindo" da TV: um item por anime, com o arquivo que o usuário viu por último nele, do anime
  visto mais recentemente pro mais antigo (desempate por `id`). Entram também os arquivos já
  assistidos: o cliente decide entre continuar e ir pro próximo episódio pelo `watchProgress`.
  Cada item traz o card do anime (`AnimeBindingSummary`), o arquivo (`VideoFileResponse`, com
  `tmdbPairing` e `watchProgress`) e o `thumbnail` 16:9 — o still grande do TMDB quando o arquivo
  está pareado, senão o banner do anime (mesma regra do card de download do `torrent`). Arquivo de
  pasta sem anime vinculado fica de fora; `404` se o usuário não existir.
- `POST /v1/users/{userId}/history` — marca um arquivo como assistido pela TV (`fileId` no
  corpo): cria a linha se o perfil nunca abriu o arquivo, ou atualiza a que existe, com
  `watched = true`, posição `0` e `lastWatchedAt` agora — o anime sobe pro começo dos últimos
  assistidos. A duração fica como está (`null` em linha nova). Idempotente: marcar de novo só
  renova o `lastWatchedAt` e zera a posição. `404` se o usuário ou o arquivo não existir.
- `DELETE /v1/users/{userId}/history/{fileId}` — apaga a linha do perfil no arquivo, como se
  nunca tivesse aberto: some o `watchProgress`, e o anime cai pro arquivo visto antes dele nos
  últimos assistidos (ou sai, se era o único). Idempotente: arquivo sem linha (ou que nem existe)
  responde `204`; `404` só se o usuário não existir.
- Fora da tag `User`, `GET /v1/metadata/animes/{anilistId}/franchise?userId=` traz
  `inWatchlist`: se o anime da rota (não necessariamente a raiz) está na lista do usuário
  (ver `domain/anime/README.md`).
- Fora da tag `User`, o progresso aparece em `GET /v1/metadata/animes/{anilistId}/episodes?userId=`,
  com o `watchProgress` de cada episódio (ver `domain/anime/README.md`), e é gravado pelo
  heartbeat de `POST /v1/playback/sessions/{sessionId}/heartbeat` (ver
  `domain/playback/README.md`).

## Regras do histórico

- Só grava a sessão iniciada com `userId`, e só no heartbeat que traz `positionSeconds`. Sessão
  sem usuário, heartbeat sem corpo ou sem posição só renovam o TTL.
- `positionSeconds` é a posição na mídia (mesma semântica do seek), não o `currentTime` da
  playlist.
- Uma linha por usuário e arquivo (`UNIQUE (user_id, file_id)`): cada heartbeat sobrescreve a
  posição, a duração e o `lastWatchedAt`. Não há soma de tempo assistido.
- Assistido = alguma posição recebida chegou a 90% da duração (`WATCHED_THRESHOLD`), mesmo
  padrão de Plex/Jellyfin/Emby. Uma vez `true`, continua `true`: rever o episódio do começo não
  desmarca.
- A duração vem do probe feito no início da sessão (`PlaybackSession.durationSeconds`). Sem
  duração no probe, o arquivo nunca vira assistido pelo heartbeat.
- Marcação manual (`markFileWatched`, sem sessão): `watched = true`, posição `0` e
  `lastWatchedAt` agora, sem mexer na duração. Tirar a marcação (`removeWatchHistoryItem`) apaga a
  linha em vez de voltar `watched` pra `false`: o arquivo fica como nunca aberto. Um heartbeat
  posterior de uma sessão do arquivo cria a linha de novo, pela regra normal.

## Dependências internas e externas

- `anime` — `AnimeService.findOrThrow` (valida o anime adicionado à lista) e
  `AnimeOverrideService.toBindingSummary` (card dos itens da lista); nos últimos assistidos,
  `AnimeService.findByFolders` (animes da página), `AnimeOverrideService.resolveBanner` (imagem
  de reserva) e `AnimeTmdbFilePairingService.getTmdbFilePairingsByFile` (pairings da página);
  `WatchlistItem.anime` referencia `Anime`.
- `videofile` — `WatchHistory.videoFile` referencia `VideoFile`; o `UserMapper.toEpisode`
  converte esse model no `VideoFileResponse` de cada item dos últimos assistidos;
  `VideoFileService.findOrThrow` valida o arquivo marcado como assistido.
- `utils.TmdbImageUtils` — URL do still do episódio no `thumbnail` dos últimos assistidos.
- `exceptions.ResourceNotFoundException` — usuário, anime ou arquivo inexistente.

## Módulos relacionados

- **`playback`** usa `UserService.findOrThrow` no início da sessão com `userId` e
  `UserService.recordWatchProgress` no heartbeat com posição; `PlaybackSession.user` referencia
  `User`.
- **`anime`** usa `UserService.findWatchProgressByFiles` na listagem de episódios com `userId` e
  `UserService.isInWatchlist` na franquia com `userId`.
  Com a dependência de `user` em `anime` (lista de títulos), forma o ciclo `anime ↔ user`,
  service a service (ver `docs/ARQUITETURA_DO_SISTEMA.md`).
- **`torrent`** usa `UserService.findWatchProgressByFiles` na listagem de downloads com `userId`.

## Pontos de entrada

- `UserResource` (implementa `UserApi` gerado) — só delega pro `UserService`.

## Fluxos importantes

- `recordWatchProgress`: busca a linha por `(user, file)` ou cria uma nova com
  `watched = false` → grava posição, duração e `lastWatchedAt = now` → se a duração é conhecida
  e a posição ≥ 90% dela, `watched = true`.
- `removeUserWatchlistItem`: valida o usuário → busca o item por `(user, anime)` → apaga se
  existir; sem item, não faz nada.
- `markFileWatched`: valida o usuário e o arquivo → busca a linha por `(user, file)` ou cria uma
  nova → `watched = true`, posição `0`, `lastWatchedAt = now`.
- `removeWatchHistoryItem`: valida o usuário → busca a linha por `(user, file)` → apaga se
  existir; sem linha, não faz nada.
- `isInWatchlist`: valida o usuário → busca o item por `(user, anime)` (uma linha, pela
  `UNIQUE (user_id, anilist_id)`), sem carregar a lista.
- `findWatchProgressByFiles`: valida o usuário → uma consulta (`videoFile.id in ...`) com os ids
  da página de episódios → mapa `fileId → WatchProgress`; arquivo nunca aberto fica fora do mapa.
- `listUserWatchHistory`: valida o usuário → `WatchHistory.findLatestPerAnimePageByUser`, uma
  consulta paginada no banco que já traz o arquivo: a linha do usuário sem outra dele na mesma
  pasta com `lastWatchedAt` maior (no empate, `id` maior), só de pasta com anime vinculado — "um
  por anime" vira "um por pasta" porque `Anime.folder` é único → os pairings TMDB e os animes
  das pastas da página, uma consulta cada → cada item: card do anime, arquivo com `tmdbPairing` e
  `watchProgress`, e o `thumbnail`. O item, o arquivo e a página saem do `UserMapper`
  (`toWatchHistoryItem`, `toEpisode`, `toWatchHistoryItemPage`); só a escolha do `thumbnail`
  fica no service. Sem migration: a `UNIQUE (user_id, file_id)` já indexa por
  usuário, e o histórico de um perfil é pequeno.

## Arquivos críticos

- `service/UserService.java` — cadastro, histórico, lista, últimos assistidos e a regra de
  assistido.
- `mapper/UserMapper.java` — DTOs do perfil e do progresso, e os itens e páginas da lista e dos
  últimos assistidos.
- `model/WatchHistory.java` — progresso por usuário e arquivo (`user_watch_history`).
- `model/WatchlistItem.java` — título na lista (`user_watchlist_item`).
- `model/User.java` — perfil (`app_user`; `user` é palavra reservada no Postgres).

## Observações técnicas e débitos identificados

- Não há autenticação: qualquer cliente pode ler e gravar o histórico e a lista de qualquer
  `userId`.
- Remover usuário apaga o histórico e a lista dele (`ON DELETE CASCADE`) e desvincula as sessões
  de playback (`ON DELETE SET NULL`). A sessão não é apagada junto porque apagar a linha direto
  no banco deixaria o `ffmpeg` e a pasta de trabalho órfãos — o encerramento do processo só
  acontece no reinício ou na varredura de expiração do `playback`. Remover um arquivo apaga o
  histórico dele; remover um anime tira ele das listas.

# Как обновить poisq?

## Обновление

В папке с `docker-compose.yml`:

```bash
docker compose pull
docker compose up -d
```

Команда скачает свежие образы poisq и Navidrome и пересоздаст только изменившиеся контейнеры. Данные в `./data`, `./poisq-data` и музыка не затрагиваются. Чтобы обновить только poisq:

```bash
docker compose pull poisq && docker compose up -d poisq
```

Если подключён сервис выравнивания, добавьте профиль: `docker compose --profile aligner pull`.

## Как часто выходят образы

- `ghcr.io/f5go/poisq:latest` собирается при каждом изменении в ветке `main` и дополнительно раз в неделю. Еженедельная сборка приносит исправления безопасности `ffmpeg` и `chromaprint` из Alpine, даже если код не менялся.
- Перед публикацией CI прогоняет тесты и проверяет, что распознавание по звуку в собранном образе работает.

## Миграции

poisq обновляет схему своей базы сам при запуске. Сохранённые отпечатки звука при обновлении не пересчитываются; если формат изменится, poisq сам поставит треки в очередь заново.

## Перед большим обновлением

Сделайте [резервную копию](./backup) папок `data` и `poisq-data`. Это пара секунд и полная гарантия отката.

## Если после обновления сервис не запускается

Такое бывает, если взять новый `docker-compose.yml` поверх старых данных: теперь сервисы работают от обычного пользователя, а база и ключи poisq лежат в отдельной папке `poisq-data`. Во всех командах `1000:1000` — ваши UID:GID из строки `user:`.

**poisq пишет `[FATAL] Хранилище poisq`, а Navidrome — `unable to open database file` или запустился пустым.** Верните в `docker-compose.yml` прежнее подключение `/data` у обоих сервисов (для тома — и его имя в разделе `volumes:` в конце файла), сделайте [резервную копию](./backup) и перенесите файлы poisq. Вместо `$PWD/data` подставьте то, что стоит перед `:/data`: папку или полное имя тома из `docker volume ls`.

```bash
docker compose down
docker run --rm -v "$PWD/data:/old" -v "$PWD/poisq-data:/new" alpine:3.24 sh -c 'set -e
  [ ! -e /new/poisq.db ] || { echo "poisq-data: poisq.db already exists"; exit 1; }
  for f in poisq.db poisq.db-wal poisq.db-shm .poisq_master_key secure-transport aliases.json; do
    if [ -e "/old/$f" ]; then mv "/old/$f" /new/; fi
  done
  chown -R 1000:1000 /old /new; chmod 700 /new'
docker compose up -d
```

Если команда ответила `already exists`, а poisq успел создать пустую базу, уберите её в сторону (`mv poisq-data poisq-data.old`) и повторите.

**`aligner` пишет `[FATAL] нет прав на запись`.** Отдайте ему кэш прежних запусков:

```bash
docker compose --profile aligner stop aligner
docker compose --profile aligner run --rm --cap-add CHOWN --user 0:0 aligner chown -R 1000:1000 /cache
docker compose --profile aligner up -d aligner
```

## Откат

Если новая версия повела себя не так, верните прежний образ по его digest из журнала `docker compose pull` или из истории пакета на GitHub и восстановите `data` и `poisq-data` из резервной копии:

```yaml
    image: ghcr.io/f5go/poisq@sha256:<digest>
```

## Автообновление

Watchtower и подобные инструменты работают с poisq как с любым контейнером. Для сервиса, который пишет в вашу медиатеку, спокойнее обновляться вручную, предварительно сделав копию `data` и `poisq-data`.

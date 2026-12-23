# Как добавить poisq к Navidrome?

poisq добавляется вторым сервисом в тот же `docker-compose.yml`. Ему нужны три вещи от Navidrome:

1. **Сеть.** poisq обращается к Navidrome по имени `navidrome` внутри docker-сети, поэтому оба сервиса должны быть в одном файле (или в одной сети).
2. **Папка данных.** poisq читает базу `navidrome.db`, чтобы знать каталог. Свою базу и ключи он хранит отдельно, в `poisq-data`: у Navidrome к ним доступа нет.
3. **Папка с музыкой.** Та же папка и **по тому же пути `/music`**, но с правом записи: poisq пишет туда `.lrc`, `cover.jpg` и исправленные теги.

## 1. Допишите poisq в `docker-compose.yml`

Создайте папку для базы и ключей poisq. Владелец тот же, что в строке `user:`:

```bash
mkdir -p ~/poisq/poisq-data
sudo chown 1000:1000 ~/poisq/poisq-data
sudo chmod 700 ~/poisq/poisq-data
```

Откройте файл из прошлого шага и приведите его к такому виду. Изменения в сервисе `navidrome` отмечены комментариями.

```yaml
services:
  navidrome:
    image: navidrome/navidrome:latest
    container_name: navidrome
    user: 1000:1000
    # Порт больше не публикуем: к Navidrome ходит только poisq по docker-сети.
    # Веб-интерфейс Navidrome дома открывается через домашний порт poisq (:4536).
    # ports:
    #   - "4533:4533"
    restart: unless-stopped
    environment:
      ND_LOGLEVEL: info
    volumes:
      - ./data:/data
      - /path/to/your/music:/music:ro

  poisq:
    image: ghcr.io/f5go/poisq:latest
    container_name: poisq
    user: 1000:1000
    security_opt: ["no-new-privileges:true"]
    cap_drop: ["ALL"]
    read_only: true
    tmpfs: ["/tmp:size=256m,mode=1777"]
    restart: unless-stopped
    depends_on:
      - navidrome
    ports:
      - "4534:4534"            # публичный порт: Subsonic и защищённый вход
      - "192.168.1.10:4536:4536"  # домашний порт: замените на адрес сервера в домашней сети
      - "127.0.0.1:4535:4535"  # Studio: только с самого сервера
    environment:
      NAVIDROME_URL: "http://navidrome:4533"
      LAN_LISTEN_ADDR: ":4536"
      POISQ_DB_PATH: "/config/poisq.db"
      ALIASES_FILE: "/config/aliases.json"
    volumes:
      - ./data:/data                    # та же папка данных, что у Navidrome
      - ./poisq-data:/config            # база и ключи poisq, только для него
      - /path/to/your/music:/music      # та же музыка, но с записью
```

Остальные настройки poisq по умолчанию уже подходят под эту схему: база Navidrome ищется в `/data/navidrome.db`, музыка — в `/music`. Полный список — в [справочнике переменных](/reference/configuration).

## 2. Почему порты именно такие

poisq слушает три порта, и у каждого своя аудитория:

| Порт | Кто подключается | Можно открывать в интернет? |
|---|---|---|
| **4534** публичный | Приложение poisq и Subsonic-клиенты из интернета. Пропускает только Subsonic API и защищённый вход; веб-интерфейс Navidrome здесь закрыт. | Да, это единственный такой порт. Как это сделать безопасно — в разделе [Доступ из интернета](/guides/internet). |
| **4536** домашний | Любые Subsonic-плееры и веб-интерфейс Navidrome в домашней сети. Отвечает только частным и VPN-адресам. | **Нет.** |
| **4535** Studio | Ваш браузер. Отвечает только частным и VPN-адресам. | **Нет.** |

Порт Navidrome 4533 больше не нужен снаружи: администратора вы уже создали, а интерфейс Navidrome теперь открывается на `http://<IP-сервера>:4536`.

## 3. Запустите

```bash
docker compose up -d
docker compose logs -f poisq
```

При первом запуске poisq создаёт `poisq.db`, мастер-ключ шифрования и читает каталог из Navidrome. Ошибок вида `no such table` или `unable to open` в журнале быть не должно.

## 4. Права на файлы

poisq работает от пользователя из строки `user:`, поэтому этот пользователь должен уметь писать в папку с музыкой: проще всего указать UID:GID её владельца (`ls -n /path/to/your/music`). Новые папки и файлы получают права родительской папки. В папках с ACL (TrueNAS, SMB-ресурсы) права наследуются, как у файлов, созданных по сети.

## Проверка

```bash
docker compose ps
```

- [ ] Оба контейнера в состоянии `running`.
- [ ] `http://<IP-сервера>:4536` из домашней сети открывает вход в Navidrome.
- [ ] В папке `~/poisq/poisq-data` появились `poisq.db` и `.poisq_master_key`.

::: warning Сохраните `.poisq_master_key`
Этим файлом зашифрованы ключи сервисов, которые вы добавите в Studio. Без него после переноса на другой сервер ключи придётся вводить заново. Вместо файла можно задать ключ сами через переменную `POISQ_SECRET_KEY`. Подробнее — в разделе [Резервное копирование](/operate/backup).
:::

::: details В репозитории `docker-compose.yml` выглядит иначе
Файл [`docker-compose.yml`](https://github.com/F5GO/poisq/blob/main/docker-compose.yml) в корне репозитория построен по той же схеме, но подробнее прокомментирован. Там же описан необязательный сервис `aligner`, о нём — в разделе [Точные тайминги](/guides/aligner).
:::

## Если что-то пошло не так

| Признак | Причина и решение |
|---|---|
| poisq перезапускается, в журнале ошибка про `navidrome.db` | Папка данных у сервисов разная. У обоих должно быть одинаковое `./data:/data`. |
| Studio пишет «Музыка пока не найдена» | Navidrome ещё сканирует или пути к музыке разные. Музыка должна быть смонтирована в `/music` у обоих сервисов. |
| Применение исправлений заканчивается ошибкой записи | Музыка смонтирована у poisq с `:ro`. Уберите `:ro` у сервиса `poisq`. Или пользователь из `user:` не может писать в папку с музыкой. |
| В журнале `unable to open database file` или `permission denied` для `/config` | Папка `poisq-data` принадлежит другому пользователю. Повторите `chown` из шага 1. |

**Дальше:** [первый запуск →](./first-run)

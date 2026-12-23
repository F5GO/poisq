# Как поднять Navidrome?

poisq — надстройка над Navidrome: он читает базу Navidrome, проверяет пароли через Navidrome и проксирует к нему всё, что не умеет сам. Поэтому сначала запускаем Navidrome, и запускаем его **так, как советует официальная документация**: [navidrome.org/docs/installation/docker](https://www.navidrome.org/docs/installation/docker/).

::: tip Navidrome уже работает?
Если Navidrome у вас запущен в Docker, этот шаг можно пропустить. Запишите, где лежат его папка данных (`/data`) и папка с музыкой (`/music`), и переходите к [добавлению poisq](./poisq).
:::

## 1. Создайте папку проекта

Все файлы стека будут лежать в одной папке. Здесь появятся `docker-compose.yml` и папка `data` с базами Navidrome и poisq.

```bash
mkdir -p ~/poisq/data
cd ~/poisq
```

## 2. Выдайте папке данных правильного владельца

Navidrome в официальном примере работает не от root, а от пользователя, указанного в `user:`. Этот пользователь должен **владеть папкой данных** и **уметь читать музыку**.

```bash
# Ваши UID и GID
id -u
id -g

# Отдаём папку данных этому пользователю
sudo chown -R $(id -u):$(id -g) ~/poisq/data
```

::: warning Вы вошли как root?
Тогда `id -u` ответит `0`, и Navidrome будет работать от root. Возьмите UID:GID владельца музыки или обычного пользователя, например `1000:1000`, и укажите эти числа и в `chown`, и в строке `user:` на следующем шаге.
:::

Если музыка принадлежит другому пользователю (часто на NAS), возьмите UID:GID владельца музыки из `ls -n /path/to/your/music` и отдайте папку `data` ему.

## 3. Создайте `docker-compose.yml`

Это официальный пример Navidrome, в котором заполнены пути:

```yaml
services:
  navidrome:
    image: navidrome/navidrome:latest
    container_name: navidrome
    user: 1000:1000 # владелец папки data, умеет читать музыку
    ports:
      - "4533:4533"
    restart: unless-stopped
    environment:
      ND_LOGLEVEL: info
    volumes:
      - ./data:/data
      - /path/to/your/music:/music:ro
```

Что здесь важно:

| Строка | Зачем |
|---|---|
| `user: 1000:1000` | Замените на свои UID:GID из шага 2. Без этой строки Navidrome работает от root, официальная документация не советует так делать. |
| `./data:/data` | База Navidrome `navidrome.db` и кэш. Позже эту же папку подключит poisq. |
| `/path/to/your/music:/music:ro` | Ваша музыка. Navidrome достаточно чтения (`:ro`). |
| `4533:4533` | Порт веб-интерфейса. Он нужен сейчас, чтобы создать администратора. На следующем шаге мы его закроем. |

::: info Переменные `PUID` и `PGID` не работают
Это соглашение образов linuxserver.io. Образ Navidrome их игнорирует, используйте `user:`.
:::

## 4. Запустите

```bash
docker compose up -d
docker compose logs -f navidrome
```

В журнале должны появиться строки `Creating DB Schema`, `Scanner: Starting scan` и `Navidrome server is ready!`. Выйти из журнала: `Ctrl+C`.

## 5. Создайте администратора

Откройте `http://<IP-сервера>:4533`. При первом входе Navidrome предлагает создать учётную запись администратора: введите имя, пароль и нажмите **Create Admin**. Отдельно настраивать ничего не нужно.

Пока вы это делаете, Navidrome сканирует папку с музыкой в фоне. Тысяча треков сканируется меньше минуты, пятьдесят тысяч — четверть часа и дольше.

## Проверка

- [ ] В веб-интерфейсе Navidrome видны ваши альбомы.
- [ ] В папке `~/poisq/data` появился файл `navidrome.db`.

## Если что-то пошло не так

| Признак | Причина и решение |
|---|---|
| Контейнер падает с `unable to open database file` | Пользователь из `user:` не может писать в `./data`. Повторите шаг 2. |
| Интерфейс открывается, но медиатека пустая, в журнале `open /music: permission denied` | Пользователь из `user:` не может читать музыку. Отдайте её ему или разрешите чтение всем: `sudo chmod -R a+rX /path/to/your/music`. |
| Страница не открывается | Проверьте, что контейнер запущен (`docker compose ps`) и порт 4533 не закрыт файрволом. |

Полный список настроек Navidrome — в его документации: [navidrome.org/docs/usage/configuration/options](https://www.navidrome.org/docs/usage/configuration/options/).

**Дальше:** [добавляем poisq →](./poisq)

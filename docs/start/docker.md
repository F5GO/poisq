# Как поставить Docker и Docker Compose?

poisq и Navidrome распространяются как Docker-образы и запускаются одним файлом `docker-compose.yml`. Для этого нужны Docker Engine и плагин Docker Compose v2 (команда `docker compose`, через пробел).

## Сначала проверьте, может, всё уже есть

```bash
docker --version
docker compose version
```

Если обе команды ответили версиями, переходите к [следующему шагу](./navidrome).

::: tip Старая команда `docker-compose`
Если работает только `docker-compose` через дефис, у вас устаревший Compose v1. Примеры в этой документации написаны для v2. Поставьте плагин по инструкции ниже.
:::

## Linux-сервер (Ubuntu, Debian и другие)

Ставьте по официальной инструкции Docker для своего дистрибутива: [docs.docker.com/engine/install](https://docs.docker.com/engine/install/). Плагин Compose ставится вместе с Docker Engine из официального репозитория (пакет `docker-compose-plugin`).

Чтобы запускать `docker` без `sudo`, добавьте пользователя в группу `docker` и перезайдите в систему:

```bash
sudo usermod -aG docker $USER
```

::: warning Группа docker даёт права root
Любой участник группы `docker` фактически получает права root на сервере. Добавляйте туда только свою учётную запись.
:::

## NAS

| Система | Где взять Docker |
|---|---|
| TrueNAS SCALE | Apps → Custom App или «Install via YAML» (Docker Compose встроен с версии 24.10) |
| Synology DSM 7.2+ | Пакет **Container Manager** → «Проект» принимает `docker-compose.yml` |
| Unraid | Плагин **Docker Compose Manager** из Community Applications |
| OpenMediaVault | Плагин **openmediavault-compose** |

В интерфейсах NAS вместо `docker compose up -d` обычно есть кнопка «Создать проект» или «Развернуть». Содержимое `docker-compose.yml` из этой документации вставляется туда без изменений, меняются только пути к папкам.

## macOS и Windows

Для пробы подойдёт [Docker Desktop](https://www.docker.com/products/docker-desktop/). Для постоянной работы лучше Linux-сервер или NAS: Docker Desktop засыпает вместе с компьютером.

## Проверка

```bash
docker run --rm hello-world
```

Должно появиться сообщение `Hello from Docker!`.

**Дальше:** [поднимаем Navidrome →](./navidrome)

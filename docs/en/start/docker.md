# How do I install Docker and Docker Compose?

poisq and Navidrome ship as Docker images and run from a single `docker-compose.yml` file. For that you need Docker Engine and the Docker Compose v2 plugin (the `docker compose` command, with a space).

## First, check whether you already have them

```bash
docker --version
docker compose version
```

If both commands print versions, go to the [next step](./navidrome).

::: tip The old `docker-compose` command
If only `docker-compose` with a hyphen works, you have the outdated Compose v1. The examples in this documentation are written for v2. Install the plugin as described below.
:::

## Linux server (Ubuntu, Debian and others)

Follow Docker's official instructions for your distribution: [docs.docker.com/engine/install](https://docs.docker.com/engine/install/). The Compose plugin is installed together with Docker Engine from the official repository (the `docker-compose-plugin` package).

To run `docker` without `sudo`, add your user to the `docker` group and log in again:

```bash
sudo usermod -aG docker $USER
```

::: warning The docker group grants root access
Any member of the `docker` group effectively has root access to the server. Add only your own account to it.
:::

## NAS

| System | Where to get Docker |
|---|---|
| TrueNAS SCALE | Apps → Custom App or "Install via YAML" (Docker Compose is built in since 24.10) |
| Synology DSM 7.2+ | The **Container Manager** package → "Project" accepts a `docker-compose.yml` |
| Unraid | The **Docker Compose Manager** plugin from Community Applications |
| OpenMediaVault | The **openmediavault-compose** plugin |

NAS interfaces usually offer a "Create project" or "Deploy" button instead of `docker compose up -d`. Paste the `docker-compose.yml` from this documentation there as is; only the folder paths change.

## macOS and Windows

[Docker Desktop](https://www.docker.com/products/docker-desktop/) is fine for trying things out. For permanent use, a Linux server or NAS is better: Docker Desktop goes to sleep together with the computer.

## Check

```bash
docker run --rm hello-world
```

You should see the message `Hello from Docker!`.

**Next:** [setting up Navidrome →](./navidrome)

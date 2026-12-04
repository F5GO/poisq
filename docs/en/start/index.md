# From installation to the first song

This part of the documentation is written as the sequence of questions a person asks when installing poisq for the first time. Each step answers one question and ends with a check: if the check passes, move on to the next step.

| Step | Question | Result |
|---|---|---|
| 0 | [What is poisq, and do I need it?](./what-is) | You know what you will and won't get |
| 1 | [What do I need?](./requirements) | You have a server, disk space and a music folder |
| 2 | [How do I install Docker and Docker Compose?](./docker) | `docker compose version` responds |
| 3 | [poisq doesn't work without Navidrome. How do I set up Navidrome?](./navidrome) | Navidrome runs as its official guide recommends, your music is visible |
| 4 | [How do I add poisq to Navidrome?](./poisq) | Both containers run from one `docker-compose.yml` |
| 5 | [What do I do after the first start?](./first-run) | Studio is open, the four "Getting started" steps are done |
| 6 | [How do I listen from my phone and computer?](./players) | A player is connected, smart search works |

Once the basic installation works, go on to the [How-to](/en/guides/keys) section: service keys, song lyrics, fixing tags, access from the internet, speakers.

::: tip How to read the commands
Run command blocks on the server where poisq will run, unless stated otherwise. Replace values in angle brackets, such as `<server-IP>`, with your own.
:::

::: info Studio's interface is in Russian
poisq Studio, the web panel, is currently available in Russian only. In this documentation, Studio button and section names are given in Russian, as they appear on screen, followed by an English translation in parentheses. The poisq iPhone app has an English interface.
:::

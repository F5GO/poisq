/*
 * poisq Docs — Конфигурация VitePress
 *
 * Что делает этот код и для чего он нужен:
 * Настраивает структуру разделов документации сервиса poisq на двух языках
 * (русский по умолчанию в корне, английский под /en/), переключатель языка,
 * локализацию интерфейса и локального поиска, шрифты IBM Plex Sans / IBM Plex Mono
 * и фавиконы из иконки приложения poisq.
 */

import { defineConfig } from 'vitepress'

// '/' для своего домена, '/poisq/' для f5go.github.io/poisq. Задаёт CI через DOCS_BASE.
const base = process.env.DOCS_BASE || '/'

const repo = 'https://github.com/F5GO/poisq'

// Разделы документации. prefix — '' для русского (корень) и '/en' для английского.
function sidebar(prefix, t) {
  return [
    {
      text: t.install,
      items: [
        { text: t.startHere, link: `${prefix}/start/` },
        { text: t.whatIs, link: `${prefix}/start/what-is` },
        { text: t.requirements, link: `${prefix}/start/requirements` },
        { text: t.docker, link: `${prefix}/start/docker` },
        { text: t.navidrome, link: `${prefix}/start/navidrome` },
        { text: t.addPoisq, link: `${prefix}/start/poisq` },
        { text: t.firstRun, link: `${prefix}/start/first-run` },
        { text: t.players, link: `${prefix}/start/players` }
      ]
    },
    {
      text: t.howTo,
      items: [
        { text: t.keys, link: `${prefix}/guides/keys` },
        { text: t.lyrics, link: `${prefix}/guides/lyrics` },
        { text: t.aligner, link: `${prefix}/guides/aligner` },
        { text: t.fixes, link: `${prefix}/guides/fixes` },
        { text: t.biographies, link: `${prefix}/guides/biographies` },
        { text: t.internet, link: `${prefix}/guides/internet` },
        { text: t.app, link: `${prefix}/guides/app` },
        { text: t.speakers, link: `${prefix}/guides/speakers` },
        { text: t.studioAccess, link: `${prefix}/guides/studio-access` }
      ]
    },
    {
      text: t.operate,
      items: [
        { text: t.update, link: `${prefix}/operate/update` },
        { text: t.backup, link: `${prefix}/operate/backup` },
        { text: t.troubleshooting, link: `${prefix}/operate/troubleshooting` },
        { text: t.faq, link: `${prefix}/faq` }
      ]
    },
    {
      text: t.reference,
      collapsed: true,
      items: [
        { text: t.configuration, link: `${prefix}/reference/configuration` },
        { text: t.studioSections, link: `${prefix}/studio/web-ui` },
        { text: t.iosClient, link: `${prefix}/studio/clients-tools` },
        { text: 'HTTP API', link: `${prefix}/reference/api` },
        { text: t.storage, link: `${prefix}/reference/storage-security` }
      ]
    },
    {
      text: t.architecture,
      collapsed: true,
      items: [
        { text: t.overview, link: `${prefix}/architecture/overview` },
        { text: t.searchProxy, link: `${prefix}/architecture/search-proxy` },
        { text: t.lyricsAligner, link: `${prefix}/architecture/lyrics-aligner` },
        { text: t.archBiographies, link: `${prefix}/architecture/biographies` },
        { text: t.tagger, link: `${prefix}/architecture/library-tagger` },
        { text: t.cast, link: `${prefix}/architecture/cast` },
        { text: t.keypool, link: `${prefix}/architecture/ai-keypool` }
      ]
    }
  ]
}

function nav(prefix, t) {
  return [
    { text: t.install, link: `${prefix}/start/`, activeMatch: `${prefix}/start/` },
    { text: t.howTo, link: `${prefix}/guides/keys`, activeMatch: `${prefix}/guides/` },
    { text: t.operate, link: `${prefix}/operate/update`, activeMatch: `${prefix}/operate/` },
    {
      text: t.reference,
      activeMatch: `${prefix}/(reference|studio|architecture)/`,
      items: [
        { text: t.configuration, link: `${prefix}/reference/configuration` },
        { text: t.studioSections, link: `${prefix}/studio/web-ui` },
        { text: 'HTTP API', link: `${prefix}/reference/api` },
        { text: t.architecture, link: `${prefix}/architecture/overview` }
      ]
    },
    { text: t.faqShort, link: `${prefix}/faq` }
  ]
}

const ru = {
  install: 'Установка',
  startHere: 'С чего начать',
  whatIs: '0. Что такое poisq',
  requirements: '1. Что понадобится',
  docker: '2. Docker и Compose',
  navidrome: '3. Navidrome',
  addPoisq: '4. Добавить poisq',
  firstRun: '5. Первый запуск',
  players: '6. Подключить плеер',
  howTo: 'Как сделать',
  keys: 'Ключи сервисов',
  lyrics: 'Тексты и тайминги',
  aligner: 'Точные тайминги',
  fixes: 'Теги, обложки и папки',
  biographies: 'Биографии на русском',
  internet: 'Доступ из интернета',
  app: 'Приложение poisq',
  speakers: 'Колонки',
  studioAccess: 'Studio не из дома',
  operate: 'Эксплуатация',
  update: 'Обновление',
  backup: 'Резервное копирование',
  troubleshooting: 'Что-то не работает',
  faq: 'Частые вопросы',
  faqShort: 'Вопросы',
  reference: 'Справочник',
  configuration: 'Переменные окружения',
  studioSections: 'Разделы Studio',
  iosClient: 'iOS-клиент',
  storage: 'Базы данных и безопасность',
  architecture: 'Архитектура',
  overview: 'Обзор',
  searchProxy: 'Умный поиск и прокси',
  lyricsAligner: 'Тексты и Aligner',
  archBiographies: 'Биографии артистов',
  tagger: 'Аудит, обложки и теггер',
  cast: 'Трансляция Cast',
  keypool: 'ИИ-слой и пул ключей'
}

const en = {
  install: 'Installation',
  startHere: 'Start here',
  whatIs: '0. What is poisq',
  requirements: '1. What you need',
  docker: '2. Docker and Compose',
  navidrome: '3. Navidrome',
  addPoisq: '4. Add poisq',
  firstRun: '5. First run',
  players: '6. Connect a player',
  howTo: 'How-to',
  keys: 'Service keys',
  lyrics: 'Lyrics and timings',
  aligner: 'Precise timings',
  fixes: 'Tags, covers and folders',
  biographies: 'Russian biographies',
  internet: 'Access from the internet',
  app: 'poisq app',
  speakers: 'Speakers',
  studioAccess: 'Studio away from home',
  operate: 'Operations',
  update: 'Updating',
  backup: 'Backups',
  troubleshooting: 'Troubleshooting',
  faq: 'FAQ',
  faqShort: 'FAQ',
  reference: 'Reference',
  configuration: 'Environment variables',
  studioSections: 'Studio sections',
  iosClient: 'iOS client',
  storage: 'Databases and security',
  architecture: 'Architecture',
  overview: 'Overview',
  searchProxy: 'Smart search and proxy',
  lyricsAligner: 'Lyrics and Aligner',
  archBiographies: 'Artist biographies',
  tagger: 'Audit, covers and tagger',
  cast: 'Cast',
  keypool: 'AI layer and key pool'
}

export default defineConfig({
  base,
  title: 'poisq',
  cleanUrls: true,
  lastUpdated: true,

  head: [
    ['meta', { name: 'theme-color', content: '#EBEBEB', media: '(prefers-color-scheme: light)' }],
    ['meta', { name: 'theme-color', content: '#0E0E0E', media: '(prefers-color-scheme: dark)' }],
    ['link', { rel: 'icon', type: 'image/png', sizes: '32x32', href: base + 'brand/favicon-32x32.png' }],
    ['link', { rel: 'icon', type: 'image/png', sizes: '16x16', href: base + 'brand/favicon-16x16.png' }],
    ['link', { rel: 'icon', type: 'image/png', sizes: '192x192', href: base + 'brand/icon-192.png' }],
    ['link', { rel: 'apple-touch-icon', sizes: '180x180', href: base + 'brand/apple-touch-icon.png' }],
    ['link', { rel: 'shortcut icon', href: base + 'brand/favicon.ico' }],
    ['link', { rel: 'preconnect', href: 'https://fonts.googleapis.com' }],
    ['link', { rel: 'preconnect', href: 'https://fonts.gstatic.com', crossorigin: '' }],
    [
      'link',
      {
        rel: 'stylesheet',
        href: 'https://fonts.googleapis.com/css2?family=IBM+Plex+Mono:wght@400;500&family=IBM+Plex+Sans:wght@400;500;600&display=swap'
      }
    ]
  ],

  locales: {
    root: {
      label: 'Русский',
      lang: 'ru-RU',
      description: 'Документация сервиса poisq: умный Subsonic-прокси, Studio, тексты песен, биографии артистов и трансляция Cast.',
      themeConfig: {
        nav: nav('', ru),
        sidebar: { '/': sidebar('', ru) },
        editLink: { pattern: `${repo}/edit/main/docs/:path`, text: 'Предложить правку на GitHub' },
        lastUpdated: { text: 'Обновлено' },
        outline: { level: [2, 3], label: 'На этой странице' },
        docFooter: { prev: 'Назад', next: 'Далее' },
        darkModeSwitchLabel: 'Тема',
        lightModeSwitchTitle: 'Переключить на светлую тему',
        darkModeSwitchTitle: 'Переключить на тёмную тему',
        sidebarMenuLabel: 'Разделы',
        returnToTopLabel: 'Наверх',
        langMenuLabel: 'Язык',
        notFound: {
          title: 'Страница не найдена',
          quote: 'Такой страницы нет. Возможно, она переехала.',
          linkLabel: 'На главную',
          linkText: 'На главную'
        },
        footer: { message: 'Распространяется по лицензии AGPL-3.0', copyright: 'poisq v0.0.1' }
      }
    },
    en: {
      label: 'English',
      lang: 'en-US',
      link: '/en/',
      description: 'poisq documentation: a smart Subsonic proxy, Studio, song lyrics, artist biographies and Cast.',
      themeConfig: {
        nav: nav('/en', en),
        sidebar: { '/en/': sidebar('/en', en) },
        editLink: { pattern: `${repo}/edit/main/docs/:path`, text: 'Suggest an edit on GitHub' },
        lastUpdated: { text: 'Updated' },
        outline: { level: [2, 3], label: 'On this page' },
        footer: { message: 'Released under the AGPL-3.0 license', copyright: 'poisq v0.0.1' }
      }
    }
  },

  themeConfig: {
    logo: {
      light: '/brand/mark-light.svg',
      dark: '/brand/mark-dark.svg',
      alt: 'poisq'
    },
    siteTitle: '<span class="poisq-brand-text"><span class="poisq-brand-name">poisq</span><span class="poisq-brand-sub">docs</span></span>',
    socialLinks: [{ icon: 'github', link: repo }],

    search: {
      provider: 'local',
      options: {
        locales: {
          root: {
            translations: {
              button: { buttonText: 'Поиск по документации', buttonAriaLabel: 'Поиск по документации' },
              modal: {
                displayDetails: 'Показать подробности',
                resetButtonTitle: 'Сбросить поиск',
                backButtonTitle: 'Закрыть поиск',
                noResultsText: 'Ничего не найдено по запросу',
                footer: { selectText: 'выбрать', navigateText: 'перейти', closeText: 'закрыть' }
              }
            }
          }
        }
      }
    }
  }
})

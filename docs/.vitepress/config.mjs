/*
 * poisq Docs — Конфигурация VitePress
 *
 * Что делает этот код и для чего он нужен:
 * Настраивает структуру разделов документации сервиса poisq, русскую локализацию
 * интерфейса и локального поиска, подключение шрифтов IBM Plex Sans / IBM Plex Mono
 * и фавиконов из бренд-ресурсов poisq Studio.
 */

import { defineConfig } from 'vitepress'

// '/' для своего домена, '/poisq/' для f5go.github.io/poisq. Задаёт CI через DOCS_BASE.
const base = process.env.DOCS_BASE || '/'

export default defineConfig({
  lang: 'ru-RU',
  base,
  title: 'poisq',
  description: 'Документация сервиса poisq: умный Subsonic-прокси, Studio, тексты песен, биографии артистов и трансляция Cast.',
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

  themeConfig: {
    logo: {
      light: '/brand/mark-light.svg',
      dark: '/brand/mark-dark.svg',
      alt: 'poisq'
    },
    siteTitle: '<span class="poisq-brand-text"><span class="poisq-brand-name">poisq</span><span class="poisq-brand-sub">docs</span></span>',

    nav: [
      { text: 'Установка', link: '/start/', activeMatch: '/start/' },
      { text: 'Как сделать', link: '/guides/keys', activeMatch: '/guides/' },
      { text: 'Эксплуатация', link: '/operate/update', activeMatch: '/operate/' },
      {
        text: 'Справочник',
        activeMatch: '/(reference|studio|architecture)/',
        items: [
          { text: 'Переменные окружения', link: '/reference/configuration' },
          { text: 'Разделы Studio', link: '/studio/web-ui' },
          { text: 'HTTP API', link: '/reference/api' },
          { text: 'Архитектура', link: '/architecture/overview' }
        ]
      },
      { text: 'Вопросы', link: '/faq' }
    ],

    sidebar: {
      '/': [
        {
          text: 'Установка',
          items: [
            { text: 'С чего начать', link: '/start/' },
            { text: '0. Что такое poisq', link: '/start/what-is' },
            { text: '1. Что понадобится', link: '/start/requirements' },
            { text: '2. Docker и Compose', link: '/start/docker' },
            { text: '3. Navidrome', link: '/start/navidrome' },
            { text: '4. Добавить poisq', link: '/start/poisq' },
            { text: '5. Первый запуск', link: '/start/first-run' },
            { text: '6. Подключить плеер', link: '/start/players' }
          ]
        },
        {
          text: 'Как сделать',
          items: [
            { text: 'Ключи сервисов', link: '/guides/keys' },
            { text: 'Тексты и тайминги', link: '/guides/lyrics' },
            { text: 'Точные тайминги', link: '/guides/aligner' },
            { text: 'Теги, обложки и папки', link: '/guides/fixes' },
            { text: 'Биографии на русском', link: '/guides/biographies' },
            { text: 'Доступ из интернета', link: '/guides/internet' },
            { text: 'Приложение poisq', link: '/guides/app' },
            { text: 'Колонки', link: '/guides/speakers' },
            { text: 'Studio не из дома', link: '/guides/studio-access' }
          ]
        },
        {
          text: 'Эксплуатация',
          items: [
            { text: 'Обновление', link: '/operate/update' },
            { text: 'Резервное копирование', link: '/operate/backup' },
            { text: 'Что-то не работает', link: '/operate/troubleshooting' },
            { text: 'Частые вопросы', link: '/faq' }
          ]
        },
        {
          text: 'Справочник',
          collapsed: true,
          items: [
            { text: 'Переменные окружения', link: '/reference/configuration' },
            { text: 'Разделы Studio', link: '/studio/web-ui' },
            { text: 'iOS-клиент', link: '/studio/clients-tools' },
            { text: 'HTTP API', link: '/reference/api' },
            { text: 'Базы данных и безопасность', link: '/reference/storage-security' }
          ]
        },
        {
          text: 'Архитектура',
          collapsed: true,
          items: [
            { text: 'Обзор', link: '/architecture/overview' },
            { text: 'Умный поиск и прокси', link: '/architecture/search-proxy' },
            { text: 'Тексты и Aligner', link: '/architecture/lyrics-aligner' },
            { text: 'Биографии артистов', link: '/architecture/biographies' },
            { text: 'Аудит, обложки и теггер', link: '/architecture/library-tagger' },
            { text: 'Трансляция Cast', link: '/architecture/cast' },
            { text: 'ИИ-слой и пул ключей', link: '/architecture/ai-keypool' }
          ]
        }
      ]
    },

    editLink: {
      pattern: 'https://github.com/F5GO/poisq/edit/main/docs/:path',
      text: 'Предложить правку на GitHub'
    },

    socialLinks: [{ icon: 'github', link: 'https://github.com/F5GO/poisq' }],

    lastUpdated: {
      text: 'Обновлено'
    },

    outline: {
      level: [2, 3],
      label: 'На этой странице'
    },

    docFooter: {
      prev: 'Назад',
      next: 'Далее'
    },

    darkModeSwitchLabel: 'Тема',
    lightModeSwitchTitle: 'Переключить на светлую тему',
    darkModeSwitchTitle: 'Переключить на тёмную тему',
    sidebarMenuLabel: 'Разделы',
    returnToTopLabel: 'Наверх',
    langMenuLabel: 'Язык',

    search: {
      provider: 'local',
      options: {
        translations: {
          button: {
            buttonText: 'Поиск по документации',
            buttonAriaLabel: 'Поиск по документации'
          },
          modal: {
            displayDetails: 'Показать подробности',
            resetButtonTitle: 'Сбросить поиск',
            backButtonTitle: 'Закрыть поиск',
            noResultsText: 'Ничего не найдено по запросу',
            footer: {
              selectText: 'выбрать',
              navigateText: 'перейти',
              closeText: 'закрыть'
            }
          }
        }
      }
    },

    footer: {
      message: 'Распространяется по лицензии AGPL-3.0',
      copyright: 'poisq v0.0.1'
    }
  }
})

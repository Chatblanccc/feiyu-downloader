'use strict';
const { ipcRenderer } = require('electron');
window.addEventListener('DOMContentLoaded', () => {
  const finish = document.getElementById('finish');
  document.getElementById('site').textContent = new URL(location.href).searchParams.get('site');
  ipcRenderer.on('feiyu-login:location', (_event, {host,canFinish}) => {
    document.getElementById('location').textContent = host;
    finish.disabled = !canFinish;
  });
  finish.addEventListener('click', () => ipcRenderer.send('feiyu-login:decision', true));
  document.getElementById('cancel').addEventListener('click', () => ipcRenderer.send('feiyu-login:decision', false));
});

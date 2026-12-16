const $ = (s) => document.querySelector(s);
let cur = '';
let items = [];
let sortMode = 0;
let busy = false;

function fmt(n) {
  if (n >= 1073741824) return (n / 1073741824).toFixed(2) + ' GB';
  if (n >= 1048576) return (n / 1048576).toFixed(1) + ' MB';
  if (n >= 1024) return (n / 1024).toFixed(0) + ' KB';
  return n + ' B';
}
function join(dir, name) {
  return dir ? dir.replace(/\/+$/, '') + '/' + name : name;
}
function setConn(t, ok) {
  const c = $('#conn');
  c.textContent = t;
  c.classList.toggle('on', !!ok);
}

async function load(dir) {
  try {
    setConn('加载中…');
    const r = await fetch('/files/api/list?path=' + encodeURIComponent(dir || ''));
    if (!r.ok) throw new Error('HTTP ' + r.status);
    const j = await r.json();
    cur = j.path || '';
    items = j.items || [];
    render();
    setConn('就绪', true);
  } catch (e) {
    setConn('连接失败：' + e.message);
  }
}

function crumbs() {
  const box = $('#crumbs');
  box.innerHTML = '';
  const root = document.createElement('a');
  root.textContent = '根目录';
  root.onclick = () => load('');
  box.appendChild(root);
  const parts = cur.split('/').filter(Boolean);
  let acc = '';
  parts.forEach((p) => {
    acc = acc ? acc + '/' + p : p;
    const sep = document.createElement('span');
    sep.className = 'sep';
    sep.textContent = '/';
    box.appendChild(sep);
    const a = document.createElement('a');
    a.textContent = p;
    const target = acc;
    a.onclick = () => load(target);
    box.appendChild(a);
  });
}

const VIDEO_EXT = ['mp4', 'mkv', 'mov', 'webm', 'm4v', 'avi', 'flv', 'ts', 'm2ts', 'wmv', '3gp'];

function isVideo(name) {
  const i = name.lastIndexOf('.');
  return i > 0 && VIDEO_EXT.includes(name.slice(i + 1).toLowerCase());
}

function render() {
  crumbs();
  $('#title').textContent = cur ? cur.split('/').pop() : 'Files';
  const list = $('#list');
  list.innerHTML = '';
  const q = ($('#search').value || '').toLowerCase();
  const view = items.filter((i) => !q || i.name.toLowerCase().includes(q));
  view.sort((a, b) => {
    if (a.dir !== b.dir) return a.dir ? -1 : 1;
    if (sortMode === 1) return b.size - a.size;
    if (sortMode === 2) return b.mtime - a.mtime;
    return a.name.localeCompare(b.name, 'zh');
  });

  if (!view.length) {
    list.innerHTML = '<div class="empty">空目录</div>';
  }
  view.forEach((it) => {
    const row = document.createElement('div');
    row.className = 'item';
    const ico = document.createElement('div');
    ico.className = 'ico' + (it.dir ? ' dir' : '');
    ico.textContent = it.dir ? '📁' : '📄';
    const nm = document.createElement('div');
    nm.className = 'name';
    nm.textContent = it.name;
    const sz = document.createElement('div');
    sz.className = 'size';
    sz.textContent = it.dir ? '' : fmt(it.size);
    row.append(ico, nm, sz);
    row.onclick = () => {
      const p = join(cur, it.name);
      if (it.dir) { load(p); return; }
      if (isVideo(it.name)) {
        window.open('/files/player.html?path=' + encodeURIComponent(p) + '&name=' + encodeURIComponent(it.name), '_blank');
      } else {
        window.open('/files/raw?path=' + encodeURIComponent(p), '_blank');
      }
    };
    row.oncontextmenu = (e) => {
      e.preventDefault();
      if (confirm('删除「' + it.name + '」？')) del(join(cur, it.name));
    };
    list.appendChild(row);
  });
  $('#vol').textContent = view.length + ' 项';
}

async function del(path) {
  try {
    const r = await fetch('/files/api/del?path=' + encodeURIComponent(path));
    if (!r.ok) throw new Error('HTTP ' + r.status);
    load(cur);
  } catch (e) {
    setConn('删除失败：' + e.message);
  }
}

function putFile(dir, name, file, onProgress) {
  return new Promise((res, rej) => {
    const xhr = new XMLHttpRequest();
    xhr.open('PUT', '/files/api/put?dir=' + encodeURIComponent(dir) + '&name=' + encodeURIComponent(name));
    xhr.upload.onprogress = (e) => {
      if (e.lengthComputable && onProgress) onProgress(e.loaded / e.total);
    };
    xhr.onload = () => (xhr.status >= 200 && xhr.status < 300 ? res() : rej(new Error('HTTP ' + xhr.status)));
    xhr.onerror = () => rej(new Error('网络错误'));
    xhr.send(file);
  });
}

async function uploadFiles(files, keepRel) {
  if (!files.length || busy) return;
  busy = true;
  $('#prog').classList.remove('hidden');
  let ok = 0;
  let fail = 0;
  for (let i = 0; i < files.length; i++) {
    const f = files[i];
    const rel = keepRel ? (f.webkitRelativePath || f.name) : f.name;
    const parts = rel.split('/');
    const name = parts.pop();
    const sub = parts.join('/');
    const dir = join(cur, sub);
    $('#ptext').textContent = '上传 ' + (i + 1) + '/' + files.length + '  ' + name;
    try {
      await putFile(dir, name, f, (p) => {
        $('#bar').style.width = (((i + p) / files.length) * 100).toFixed(1) + '%';
      });
      ok++;
    } catch (e) {
      fail++;
    }
  }
  $('#bar').style.width = '100%';
  setTimeout(() => {
    $('#prog').classList.add('hidden');
    $('#bar').style.width = '0';
  }, 600);
  busy = false;
  setConn('上传完成 ' + ok + ' 个' + (fail ? '，失败 ' + fail + ' 个' : ''), true);
  load(cur);
}

async function mkdir() {
  const name = prompt('新建文件夹名称');
  if (!name) return;
  try {
    const r = await fetch('/files/api/mkdir?dir=' + encodeURIComponent(cur) + '&name=' + encodeURIComponent(name));
    if (!r.ok) throw new Error('HTTP ' + r.status);
    load(cur);
  } catch (e) {
    setConn('新建失败：' + e.message);
  }
}

$('#refresh').onclick = () => load(cur);
$('#search').oninput = render;
$('#sort').onclick = () => {
  sortMode = (sortMode + 1) % 3;
  $('#sort').textContent = ['≡', '⇕', '⏱'][sortMode];
  render();
};
$('#zip').onclick = () => {
  window.location.href = '/files/api/zip?path=' + encodeURIComponent(cur);
};
$('#mkdir').onclick = mkdir;
$('#up').onclick = () => $('#picker').click();
$('#updir').onclick = () => $('#pickerDir').click();
$('#picker').onchange = (e) => uploadFiles(e.target.files, false);
$('#pickerDir').onchange = (e) => uploadFiles(e.target.files, true);
$('#more').onclick = () => {
  const info = 'HTTPFS Web\n当前目录：/' + cur + '\n项数：' + items.length;
  alert(info);
};
document.querySelectorAll('.icons button').forEach((b) => {
  b.onclick = () => {
    const act = b.dataset.act;
    if (act === 'theme') document.body.classList.toggle('light');
    if (act === 'info') alert('HTTPFS 1.0\nHTTP / WebDAV 文件服务');
    if (act === 'setting') alert('请在手机 APP 里修改设置');
  };
});

load('');
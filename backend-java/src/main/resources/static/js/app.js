/* === SFT Master Frontend App === */
(function(){
'use strict';

// ===== State =====
const state = {
  page: 'dashboard',
  userId: 1
};

// ===== DOM refs =====
const $ = (sel) => document.querySelector(sel);
const $$ = (sel) => document.querySelectorAll(sel);

const contentEl = $('#content');
const titleEl = $('#page-title');
const userIdInput = $('#userIdInput');
const modalOverlay = $('#modal-overlay');
const modalTitle = $('#modal-title');
const modalBody = $('#modal-body');
const modalClose = $('#modalClose');

// ===== Helpers =====
function formatTs(ts) {
  if (!ts) return '-';
  const d = new Date(typeof ts === 'number' ? ts : ts + (ts.length < 13 ? '000' : ''));
  if (isNaN(d.getTime())) return String(ts);
  return d.toLocaleString('zh-CN');
}

function statusBadge(status) {
  if (!status) return '<span class="badge badge-neutral">-</span>';
  const s = String(status).toUpperCase();
  const cls =
    /SUCCEEDED|READY|VALID|RUNNING|ACTIVE/.test(s) ? 'badge-success' :
    /QUEUED|PREPARING|STARTING|CREATED|VALIDATING/.test(s) ? 'badge-info' :
    /FAILED|INVALID|CANCELED|STOPPED|ERROR/.test(s) ? 'badge-danger' :
    /CANCEL_REQUESTED|STOPPING|INTERRUPTED/.test(s) ? 'badge-warning' :
    'badge-neutral';
  return `<span class="badge ${cls}">${s}</span>`;
}

function truncate(str, n) {
  if (!str) return '-';
  return str.length > n ? str.substring(0, n) + '...' : str;
}

// ===== Toast =====
function toast(msg, type) {
  type = type || 'info';
  var el = document.createElement('div');
  el.className = 'toast toast-' + type;
  el.textContent = msg;
  $('#toast-container').appendChild(el);
  setTimeout(function(){ el.remove(); }, 3000);
}

// ===== API Client =====
var API_BASE = '';

function api(path, opts) {
  opts = opts || {};
  var headers = opts.headers || {};
  if (state.userId) headers['X-User-Id'] = String(state.userId);
  if (opts.body && typeof opts.body === 'object' && !(opts.body instanceof FormData)) {
    headers['Content-Type'] = 'application/json';
    opts.body = JSON.stringify(opts.body);
  }
  return fetch(API_BASE + path, { headers: headers, method: opts.method || 'GET', body: opts.body })
    .then(function(r){ return r.json().then(function(data){ return {ok:r.ok, status:r.status, data:data}; }); })
    .catch(function(e){ toast('网络错误: ' + e.message, 'error'); throw e; });
}

function apiOk(path, opts) {
  return api(path, opts).then(function(r){ if(!r.ok) throw new Error(r.data.message || '请求失败'); return r.data.data; });
}

// ===== Modal =====
function openModal(title, html) {
  modalTitle.textContent = title;
  modalBody.innerHTML = html;
  modalOverlay.classList.remove('hidden');
}

function closeModal() { modalOverlay.classList.add('hidden'); }

modalClose.addEventListener('click', closeModal);
modalOverlay.addEventListener('click', function(e){ if(e.target === modalOverlay) closeModal(); });

// ===== Navigation =====
$$('#nav .nav-item').forEach(function(item){
  item.addEventListener('click', function(e){
    e.preventDefault();
    navigate(this.getAttribute('data-page'));
  });
});

function navigate(page) {
  state.page = page;
  $$('#nav .nav-item').forEach(function(el){ el.classList.toggle('active', el.getAttribute('data-page') === page); });
  var titles = {dashboard:'仪表盘', users:'用户管理', datasets:'数据集管理', experiments:'实验管理', training:'训练任务', models:'模型 & 部署', conversations:'对话', evaluations:'评测管理'};
  titleEl.textContent = titles[page] || page;
  contentEl.innerHTML = '<div class="loading-spinner"><div class="spinner"></div><p>加载中...</p></div>';
  (renderers[page] || function(){ contentEl.innerHTML = '<div class="empty-state"><p>页面未找到</p></div>'; })();
}

userIdInput.addEventListener('change', function(){ state.userId = parseInt(this.value) || 1; navigate(state.page); });

// ===== JSON display =====
function jsonPreview(obj, maxLen) {
  maxLen = maxLen || 200;
  try {
    var s = typeof obj === 'string' ? obj : JSON.stringify(obj, null, 2);
    return '<pre style="font-size:11px;max-height:200px;overflow:auto;background:var(--color-bg);padding:8px;border-radius:var(--radius);">' + escapeHtml(s.length > maxLen ? s.substring(0,maxLen) + '...' : s) + '</pre>';
  } catch(e) { return '<span style="color:var(--color-text-muted)">-</span>'; }
}

function escapeHtml(s) {
  return String(s).replace(/&/g,'&amp;').replace(/</g,'&lt;').replace(/>/g,'&gt;').replace(/"/g,'&quot;');
}

// ===== Renderers =====
var renderers = {};

// --- Dashboard ---
renderers.dashboard = function() {
  apiOk('/api/dashboard/stats').then(function(stats){
    var items = [
      { label:'用户数', value:stats.users, accent:'primary', sub:'平台注册用户' },
      { label:'数据集', value:stats.datasets, accent:'info', sub:'训练数据资源' },
      { label:'实验', value:stats.experiments, accent:'info', sub:'微调实验配置' },
      { label:'训练任务', value:stats.trainingRuns, accent:'warning', sub:'进行中: '+(stats.activeTrainings||0) },
      { label:'模型产物', value:stats.modelArtifacts, accent:'success', sub:'已注册的模型' },
      { label:'部署实例', value:stats.deployments, accent:'success', sub:'运行中: '+(stats.activeDeployments||0) },
      { label:'对话', value:stats.conversations, accent:'primary', sub:'用户交互会话' },
      { label:'评测', value:stats.evaluations, accent:'primary', sub:'模型对比评测' },
    ];
    var html = '<div class="stats-grid">';
    items.forEach(function(it){
      html += '<div class="stat-card accent-'+it.accent+'"><div class="stat-label">'+it.label+'</div><div class="stat-value">'+it.value+'</div><div class="stat-sub">'+it.sub+'</div></div>';
    });
    html += '</div>';
    html += '<div class="card"><div class="card-header"><h3>快速开始</h3></div>';
    html += '<div class="quick-actions">';
    html += '<button class="btn btn-primary" onclick="navigate(\'users\')">创建用户</button>';
    html += '<button class="btn btn-secondary" onclick="navigate(\'datasets\')">上传数据集</button>';
    html += '<button class="btn btn-secondary" onclick="navigate(\'experiments\')">新建实验</button>';
    html += '<button class="btn btn-secondary" onclick="navigate(\'training\')">查看训练</button>';
    html += '</div></div>';
    contentEl.innerHTML = html;
  }).catch(function(e){
    // Fallback: still render the page with quick actions
    contentEl.innerHTML = '<div class="card"><h3>SFT Master 仪表盘</h3><p style="margin-top:12px;color:var(--color-text-secondary)">大模型监督微调平台 — 管理数据集、实验、训练、部署与评测的全流程工具。</p><div class="quick-actions" style="margin-top:16px"><button class="btn btn-primary" onclick="navigate(\'users\')">创建用户</button><button class="btn btn-secondary" onclick="navigate(\'datasets\')">上传数据集</button><button class="btn btn-secondary" onclick="navigate(\'experiments\')">新建实验</button><button class="btn btn-secondary" onclick="navigate(\'training\')">查看训练</button></div></div>';
  });
};

// --- Users ---
renderers.users = function() {
  apiOk('/api/users').then(function(users){
    var rows = '';
    (users||[]).forEach(function(u){
      rows += '<tr><td>'+u.id+'</td><td><strong>'+escapeHtml(u.username)+'</strong></td><td>'+escapeHtml(u.display_name||'')+'</td><td>'+escapeHtml(u.email||'')+'</td><td>'+statusBadge(u.status)+'</td><td style="font-size:12px;color:var(--color-text-muted)">'+formatTs(u.created_at)+'</td></tr>';
    });
    contentEl.innerHTML = buildPage('用户管理', 'users', [
      {label:'用户名', key:'username', type:'text', required:true},
      {label:'显示名称', key:'displayName', type:'text', required:true},
      {label:'邮箱', key:'email', type:'email', required:false}
    ], '/api/users', ['用户名','显示名称','邮箱','状态','创建时间'], rows);
  }).catch(function(){ contentEl.innerHTML = '<div class="empty-state"><p>加载失败，请确认后端服务是否已启动</p></div>'; });
};

// --- Datasets ---
renderers.datasets = function() {
  Promise.all([
    apiOk('/api/datasets').catch(function(){ return []; }),
    apiOk('/api/users').catch(function(){ return []; })
  ]).then(function(r){
    var datasets = r[0], users = r[1];
    var userMap = {};
    users.forEach(function(u){ userMap[u.id] = u.username; });
    var rows = '';
    (datasets||[]).forEach(function(ds){
      rows += '<tr><td>'+ds.id+'</td><td><strong>'+escapeHtml(ds.name)+'</strong></td><td>'+escapeHtml(ds.description||'')+'</td><td>v'+ds.current_version+'</td><td>'+statusBadge(ds.status)+'</td><td style="font-size:12px">'+escapeHtml(userMap[ds.user_id]||ds.user_id)+'</td><td><button class="btn btn-sm btn-secondary" onclick="viewDatasetVersions('+ds.id+')">版本</button> <button class="btn btn-sm btn-primary" onclick="showUploadModal('+ds.id+')">上传</button></td></tr>';
    });
    contentEl.innerHTML = buildPage('数据集管理', 'datasets', [
      {label:'数据集名称', key:'name', type:'text', required:true},
      {label:'描述', key:'description', type:'text', required:false}
    ], '/api/datasets', ['名称','描述','当前版本','状态','所属用户','操作'], rows);
  }).catch(function(){ contentEl.innerHTML = '<div class="empty-state"><p>加载失败</p></div>'; });
};

window.viewDatasetVersions = function(dsId) {
  apiOk('/api/datasets/'+dsId+'/versions').then(function(versions){
    var rows = '';
    (versions||[]).forEach(function(v){
      rows += '<tr><td>v'+v.version_number+' (ID '+v.id+')</td><td>'+escapeHtml(v.original_filename)+'</td><td>'+escapeHtml(v.data_format)+'</td><td>'+statusBadge(v.validation_status)+' <button onclick="researchView(\'preview\','+v.id+')">预览</button></td><td style="font-size:12px">'+formatTs(v.created_at)+'</td></tr>';
    });
    openModal('数据集 #'+dsId+' 版本历史', '<table><thead><tr><th>版本</th><th>文件名</th><th>格式</th><th>校验状态</th><th>创建时间</th></tr></thead><tbody>'+rows+'</tbody></table>');
  }).catch(function(e){ toast('加载版本失败: '+e.message, 'error'); });
};

window.showUploadModal = function(dsId) {
  openModal('上传数据集版本', '<form id="uploadForm"><div class="form-group"><label>数据格式 <span class="form-hint">ALPACA_JSONL 或 SHAREGPT_JSON</span></label><select class="form-select" name="dataFormat"><option value="ALPACA_JSONL">ALPACA_JSONL</option><option value="SHAREGPT_JSON">SHAREGPT_JSON</option><option value="ALPACA_SPLIT">Alpaca · 固定切分</option><option value="SHAREGPT_SPLIT">ShareGPT · 固定切分</option><option value="PREFERENCE_JSONL">偏好对 · DPO</option></select></div><div class="form-group"><label>选择文件</label><input type="file" class="form-input" name="file" required></div><div class="form-actions"><button type="button" class="btn btn-secondary" onclick="closeModal()">取消</button><button type="submit" class="btn btn-primary">上传</button></div></form>');
  $('#uploadForm').addEventListener('submit', function(e){
    e.preventDefault();
    var fd = new FormData();
    fd.append('dataFormat', this.dataFormat.value);
    fd.append('file', this.file.files[0]);
    var headers = {};
    if (state.userId) headers['X-User-Id'] = String(state.userId);
    fetch(API_BASE + '/api/datasets/' + dsId + '/versions', { method:'POST', headers:headers, body:fd })
      .then(function(r){ return r.json(); })
      .then(function(r){ if(r.success){ toast('上传成功', 'success'); closeModal(); navigate('datasets'); } else { toast('上传失败: '+r.message, 'error'); } })
      .catch(function(e){ toast('上传失败: '+e.message, 'error'); });
  });
};

// --- Experiments ---
renderers.experiments = function() {
  apiOk('/api/experiments').then(function(exps){
    var rows = '';
    (exps||[]).forEach(function(e){
      rows += '<tr><td>'+e.id+'</td><td><strong>'+escapeHtml(e.name)+'</strong></td><td>'+escapeHtml(e.base_model)+'</td><td>'+escapeHtml(e.finetuning_type)+'</td><td>'+statusBadge(e.status)+'</td><td style="font-size:12px">'+formatTs(e.created_at)+'</td><td><button class="btn btn-sm btn-success" onclick="startTraining('+e.id+')">开始训练</button></td></tr>';
    });
    contentEl.innerHTML = buildPage('实验管理', 'experiments', [
      {label:'实验名称', key:'name', type:'text', required:true},
      {label:'描述', key:'description', type:'text', required:false},
      {label:'基座模型', key:'baseModel', type:'text', required:true, hint:'例如 Qwen2.5-7B'},
      {label:'数据集版本 ID', key:'datasetVersionId', type:'number', required:true},
      {label:'微调方式', key:'finetuningType', type:'select', options:['LORA','QLORA','FULL'], required:true},
      {label:'学习率', key:'trainingConfig.learningRate', type:'number', required:true, hint:'0.0001'},
      {label:'训练轮数', key:'trainingConfig.numTrainEpochs', type:'number', required:true, hint:'1.0'},
      {label:'批次大小', key:'trainingConfig.perDeviceTrainBatchSize', type:'number', required:true, hint:'1'},
      {label:'梯度累积', key:'trainingConfig.gradientAccumulationSteps', type:'number', required:true, hint:'1'},
      {label:'截断长度', key:'trainingConfig.cutoffLen', type:'number', required:true, hint:'128'},
      {label:'LoRA Rank', key:'trainingConfig.loraRank', type:'number', required:true, hint:'8'},
      {label:'LoRA Alpha', key:'trainingConfig.loraAlpha', type:'number', required:true, hint:'16'},
      {label:'分布式策略', key:'trainingConfig.distributedStrategy', type:'select', options:['NONE','ZERO2','ZERO3','ZERO3_OFFLOAD'], required:true},
      {label:'最大重试', key:'trainingConfig.maxRetries', type:'number', required:true, hint:'1'}
    ], '/api/experiments', ['名称','基座模型','微调方式','状态','创建时间','操作'], rows, function(formData){
      var tc = {};
      var tcFields = ['learningRate','numTrainEpochs','perDeviceTrainBatchSize','gradientAccumulationSteps','cutoffLen','loraRank','loraAlpha','loraDropout','loraTarget','quantizationBit','gradientCheckpointing','bf16','distributedStrategy','maxRetries'];
      tcFields.forEach(function(k){
        var v = formData['trainingConfig.'+k];
        if (v !== undefined && v !== '' && v !== null) {
          if (['learningRate','numTrainEpochs','loraDropout'].indexOf(k) >= 0) tc[k] = parseFloat(v);
          else if (k === 'gradientCheckpointing' || k === 'bf16') tc[k] = v === 'true';
          else tc[k] = parseInt(v) || v;
        }
      });
      // defaults
      if (!tc.learningRate) tc.learningRate = 0.001;
      if (!tc.numTrainEpochs) tc.numTrainEpochs = 1;
      if (!tc.perDeviceTrainBatchSize) tc.perDeviceTrainBatchSize = 1;
      if (!tc.gradientAccumulationSteps) tc.gradientAccumulationSteps = 1;
      if (!tc.cutoffLen) tc.cutoffLen = 128;
      if (!tc.loraRank) tc.loraRank = 8;
      if (!tc.loraAlpha) tc.loraAlpha = 16;
      if (tc.loraDropout === undefined) tc.loraDropout = 0.1;
      if (!tc.loraTarget) tc.loraTarget = 'all';
      if (tc.gradientCheckpointing === undefined) tc.gradientCheckpointing = true;
      if (tc.bf16 === undefined) tc.bf16 = false;
      if (!tc.distributedStrategy) tc.distributedStrategy = 'NONE';
      if (tc.maxRetries === undefined) tc.maxRetries = 1;
      return {
        name: formData.name,
        description: formData.description || '',
        baseModel: formData.baseModel,
        datasetVersionId: parseInt(formData.datasetVersionId),
        finetuningType: formData.finetuningType,
        trainingConfig: tc
      };
    });
  }).catch(function(){ contentEl.innerHTML = '<div class="empty-state"><p>加载失败</p></div>'; });
};

window.startTraining = function(expId) {
  var key = 'exp-'+expId+'-run-'+Date.now();
  openModal('启动训练', '<p style="margin-bottom:12px">为实验 #'+expId+' 创建新的训练任务。</p><div class="form-group"><label>幂等键 (Idempotency-Key)</label><input class="form-input" id="idemKey" value="'+key+'"></div><div class="form-actions"><button class="btn btn-secondary" onclick="closeModal()">取消</button><button class="btn btn-success" id="doStartTraining">确认启动</button></div>');
  $('#doStartTraining').addEventListener('click', function(){
    var ik = $('#idemKey').value.trim();
    if(!ik){ toast('请输入幂等键', 'error'); return; }
    var headers = {'Idempotency-Key': ik};
    if(state.userId) headers['X-User-Id'] = String(state.userId);
    fetch(API_BASE + '/api/experiments/'+expId+'/training-runs', { method:'POST', headers:headers })
      .then(function(r){ return r.json(); })
      .then(function(r){ if(r.success){ toast('训练任务已创建', 'success'); closeModal(); navigate('training'); } else { toast('创建失败: '+r.message, 'error'); } })
      .catch(function(e){ toast('创建失败: '+e.message, 'error'); });
  });
};

// --- Training Runs ---
renderers.training = function() {
  apiOk('/api/training-runs').then(function(runs){
    var rows = '';
    (runs||[]).forEach(function(r){
      var progress = (parseFloat(r.progress)||0).toFixed(1);
      rows += '<tr><td>'+r.id+'</td><td>#'+r.run_number+' (实验:'+r.experiment_id+')</td><td>'+statusBadge(r.status)+'</td><td><div style="display:flex;align-items:center;gap:8px"><div class="progress-bar" style="flex:1"><div class="progress-fill" style="width:'+progress+'%"></div></div><span style="font-size:12px">'+progress+'%</span></div></td><td style="font-size:12px">'+formatTs(r.created_at)+'</td><td><button class="btn btn-sm btn-secondary" onclick="viewTrainingDetail('+r.id+')">详情</button> <button onclick="researchView(\'compare\','+r.id+')">对比</button> <button class="btn btn-sm btn-danger" onclick="cancelTraining('+r.id+')" '+((r.status==='SUCCEEDED'||r.status==='FAILED'||r.status==='CANCELED')?'disabled':'')+'>取消</button></td></tr>';
    });
    contentEl.innerHTML = '<div class="section-header"><h2>训练任务列表</h2><button class="btn btn-primary" onclick="navigate(\'experiments\')">+ 新建训练</button></div><div class="card"><div class="table-wrap"><table><thead><tr><th>ID</th><th>任务</th><th>状态</th><th>进度</th><th>创建时间</th><th>操作</th></tr></thead><tbody>'+rows+'</tbody></table></div></div>';
  }).catch(function(){ contentEl.innerHTML = '<div class="empty-state"><p>加载失败</p></div>'; });
};

window.viewTrainingDetail = function(id) {
  apiOk('/api/training-runs/'+id).then(function(r){
    var detail = '<div class="detail-grid">';
    ['id','experiment_id','run_number','status','progress','current_step','total_steps','current_epoch','train_loss','eval_loss','learning_rate','tokens_per_second','peak_gpu_memory_mb','worker_id','attempt_count'].forEach(function(k){
      detail += '<div class="detail-item"><div class="detail-label">'+k+'</div><div class="detail-value">'+(r[k] !== null && r[k] !== undefined ? r[k] : '-')+'</div></div>';
    });
    detail += '</div>';
    detail += '<div class="detail-item"><div class="detail-label">Error</div><div class="detail-value">'+escapeHtml(r.error_message||'无')+'</div></div>';
    openModal('训练任务 #'+id+' 详情', detail);
  }).catch(function(e){ toast('加载详情失败', 'error'); });
};

window.cancelTraining = function(id) {
  if(!confirm('确认取消训练任务 #'+id+' 吗？')) return;
  api('/api/training-runs/'+id+'/cancel', {method:'POST'}).then(function(r){
    if(r.ok){ toast('已请求取消', 'success'); navigate('training'); }
    else { toast('取消失败: '+r.data.message, 'error'); }
  }).catch(function(e){ toast('取消失败', 'error'); });
};

// --- Models & Deployments ---
renderers.models = function() {
  Promise.all([
    apiOk('/api/models').catch(function(){ return []; }),
    apiOk('/api/deployments').catch(function(){ return []; })
  ]).then(function(r){
    var models = r[0], deps = r[1];
    var mrows = '';
    (models||[]).forEach(function(m){
      mrows += '<tr><td>'+m.id+'</td><td><strong>'+escapeHtml(m.name)+'</strong></td><td>v'+escapeHtml(m.version)+'</td><td>'+escapeHtml(m.base_model||'')+'</td><td>'+statusBadge(m.status)+'</td><td style="font-size:12px">'+formatTs(m.created_at)+'</td><td><button class="btn btn-sm btn-primary" onclick="showDeployModal('+m.id+')">部署</button></td></tr>';
    });
    var drows = '';
    (deps||[]).forEach(function(d){
      drows += '<tr><td>'+d.id+'</td><td>'+escapeHtml(d.deployment_name)+'</td><td>'+escapeHtml(d.backend_type)+'</td><td>'+statusBadge(d.status)+' <button onclick="researchView(\'health\','+d.id+')">健康</button></td><td>'+escapeHtml(truncate(d.endpoint_url,40))+'</td><td style="font-size:12px">'+formatTs(d.created_at)+'</td><td><button class="btn btn-sm btn-danger" onclick="stopDeployment('+d.id+')" '+((d.status!=='RUNNING')?'disabled':'')+'>停止</button>'+ (d.status === 'STOPPED' ? '<button onclick="restartDeployment('+d.id+')">按原配置恢复</button>' : '') +'</td></tr>';
    });
    contentEl.innerHTML = '<div class="card"><div class="card-header"><h3>模型产物</h3></div><div class="table-wrap"><table><thead><tr><th>ID</th><th>名称</th><th>版本</th><th>基座模型</th><th>状态</th><th>创建时间</th><th>操作</th></tr></thead><tbody>'+mrows+'</tbody></table></div></div><div class="card"><div class="card-header"><h3>部署实例</h3></div><div class="table-wrap"><table><thead><tr><th>ID</th><th>名称</th><th>类型</th><th>状态</th><th>端点</th><th>创建时间</th><th>操作</th></tr></thead><tbody>'+drows+'</tbody></table></div></div>';
  }).catch(function(){ contentEl.innerHTML = '<div class="empty-state"><p>加载失败</p></div>'; });
};

window.showDeployModal = function(modelId) {
  openModal('部署模型 #'+modelId, '<form id="deployForm"><div class="form-group"><label>部署名称</label><input class="form-input" name="deploymentName" required></div><div class="form-group"><label>后端类型</label><select class="form-select" name="backendType"><option value="EXTERNAL_OPENAI_COMPATIBLE">外部 OpenAI 兼容</option><option value="VLLM">vLLM</option><option value="LLAMA_FACTORY">LLaMA-Factory</option></select></div><div class="form-group"><label>Base URL</label><input class="form-input" name="baseUrl" required placeholder="https://inference.example.com/v1"></div><div class="form-group"><label>Model Name</label><input class="form-input" name="modelName" required></div><div class="form-actions"><button type="button" class="btn btn-secondary" onclick="closeModal()">取消</button><button type="submit" class="btn btn-primary">部署</button></div></form>');
  $('#deployForm').addEventListener('submit', function(e){
    e.preventDefault();
    var body = {
      deploymentName: this.deploymentName.value,
      backendType: this.backendType.value,
      config: { baseUrl: this.baseUrl.value, modelName: this.modelName.value }
    };
    apiOk('/api/models/'+modelId+'/deploy', {method:'POST', body:body}).then(function(){
      toast('部署任务已创建', 'success'); closeModal(); navigate('models');
    }).catch(function(e){ toast('部署失败: '+e.message, 'error'); });
  });
};

window.stopDeployment = function(id) {
  if(!confirm('确认停止部署 #'+id+' 吗？')) return;
  api('/api/deployments/'+id+'/stop', {method:'POST'}).then(function(r){
    if(r.ok){ toast('已请求停止', 'success'); navigate('models'); }
    else { toast('停止失败: '+r.data.message, 'error'); }
  }).catch(function(e){ toast('停止失败', 'error'); });
};

// --- Conversations ---
renderers.conversations = function() {
  apiOk('/api/conversations').then(function(convs){
    var rows = '';
    (convs||[]).forEach(function(c){
      rows += '<tr><td>'+c.id+'</td><td><strong>'+escapeHtml(c.title)+'</strong></td><td>部署:'+c.deployment_id+'</td><td style="font-size:12px">'+formatTs(c.created_at)+'</td><td><button class="btn btn-sm btn-primary" onclick="openChat('+c.id+',\''+escapeHtml(c.title||'对话')+'\')">对话</button> <button class="btn btn-sm btn-secondary" onclick="viewMessages('+c.id+')">历史</button></td></tr>';
    });
    contentEl.innerHTML = '<div class="section-header"><h2>对话列表</h2><button class="btn btn-primary" onclick="showConvCreateModal()">+ 新建对话</button></div><div class="card"><div class="table-wrap"><table><thead><tr><th>ID</th><th>标题</th><th>关联部署</th><th>创建时间</th><th>操作</th></tr></thead><tbody>'+rows+'</tbody></table></div></div>';
  }).catch(function(){ contentEl.innerHTML = '<div class="empty-state"><p>加载失败</p></div>'; });
};

window.showConvCreateModal = function() {
  apiOk('/api/deployments').then(function(deps){
    var opts = '';
    (deps||[]).forEach(function(d){ opts += '<option value="'+d.id+'">#'+d.id+' '+escapeHtml(d.deployment_name)+' ('+d.status+')</option>'; });
    openModal('新建对话', '<form id="convForm"><div class="form-group"><label>标题</label><input class="form-input" name="title" required></div><div class="form-group"><label>部署实例</label><select class="form-select" name="deploymentId">'+opts+'</select></div><div class="form-group"><label>系统提示词 (可选)</label><textarea class="form-textarea" name="systemPrompt" rows="2"></textarea></div><div class="form-actions"><button type="button" class="btn btn-secondary" onclick="closeModal()">取消</button><button type="submit" class="btn btn-primary">创建</button></div></form>');
    $('#convForm').addEventListener('submit', function(e){
      e.preventDefault();
      var body = { deploymentId: parseInt(this.deploymentId.value), title: this.title.value, systemPrompt: this.systemPrompt.value || null };
      apiOk('/api/conversations', {method:'POST', body:body}).then(function(r){
        toast('对话已创建', 'success'); closeModal(); navigate('conversations');
      }).catch(function(e){ toast('创建失败: '+e.message, 'error'); });
    });
  }).catch(function(e){ toast('加载部署列表失败', 'error'); });
};

window.openChat = function(convId, title) {
  apiOk('/api/conversations/'+convId+'/messages').then(function(msgs){
    var msgHtml = '';
    (msgs||[]).forEach(function(m){
      var role = String(m.role).toLowerCase();
      msgHtml += '<div class="chat-msg '+role+'"><div>'+escapeHtml(m.content)+'</div>';
      if(m.model_name) msgHtml += '<div class="msg-meta">模型: '+escapeHtml(m.model_name)+(m.latency_ms ? ' | 延迟: '+m.latency_ms+'ms' : '')+'</div>';
      msgHtml += '</div>';
    });
    openModal('对话: '+title, '<div class="chat-container"><div class="chat-messages" id="chatMsgs">'+msgHtml+'</div><div class="chat-input-area"><textarea class="form-textarea" id="chatInput" placeholder="输入消息..." rows="2"></textarea><button class="btn btn-primary" id="chatSend">发送</button></div></div>');
    var msgsEl = $('#chatMsgs');
    msgsEl.scrollTop = msgsEl.scrollHeight;
    var sendFn = function(){
      var content = $('#chatInput').value.trim();
      if(!content) return;
      $('#chatSend').disabled = true;
      $('#chatSend').textContent = '发送中...';
      var headers = {};
      if(state.userId) headers['X-User-Id'] = String(state.userId);
      var chatHeaders = Object.assign({}, headers, {'Content-Type':'application/json'});
      fetch(API_BASE+'/api/conversations/'+convId+'/messages', {method:'POST', headers:chatHeaders, body:JSON.stringify({content:content})})
        .then(function(r){ return r.json(); })
        .then(function(r){
          if(r.success){
            msgsEl.insertAdjacentHTML('beforeend', '<div class="chat-msg user"><div>'+escapeHtml(content)+'</div></div>');
            msgsEl.insertAdjacentHTML('beforeend', '<div class="chat-msg assistant"><div>'+escapeHtml(r.data.content)+'</div><div class="msg-meta">ID:'+r.data.assistantMessageId+'</div></div>');
            msgsEl.scrollTop = msgsEl.scrollHeight;
            $('#chatInput').value = '';
          } else { toast('发送失败: '+r.message, 'error'); }
        }).catch(function(e){ toast('发送失败: '+e.message, 'error'); })
        .finally(function(){ $('#chatSend').disabled = false; $('#chatSend').textContent = '发送'; });
    };
    $('#chatSend').addEventListener('click', sendFn);
    $('#chatInput').addEventListener('keydown', function(e){ if(e.key==='Enter' && !e.shiftKey){ e.preventDefault(); sendFn(); } });
  }).catch(function(e){ toast('加载消息失败', 'error'); });
};

window.viewMessages = function(convId) {
  apiOk('/api/conversations/'+convId+'/messages').then(function(msgs){
    var rows = '';
    (msgs||[]).forEach(function(m){
      rows += '<tr><td>'+m.id+'</td><td>'+statusBadge(m.role)+'</td><td>'+escapeHtml(truncate(m.content,100))+'</td><td>'+escapeHtml(m.model_name||'')+'</td><td style="font-size:12px">'+formatTs(m.created_at)+'</td></tr>';
    });
    openModal('对话 #'+convId+' 消息历史', '<table><thead><tr><th>ID</th><th>角色</th><th>内容</th><th>模型</th><th>时间</th></tr></thead><tbody>'+rows+'</tbody></table>');
  }).catch(function(e){ toast('加载失败', 'error'); });
};

// --- Evaluations ---
renderers.evaluations = function() {
  apiOk('/api/evaluations').then(function(evals){
    var rows = '';
    (evals||[]).forEach(function(e){
      rows += '<tr><td>'+e.id+'</td><td><strong>'+escapeHtml(e.name)+'</strong></td><td>基线:'+e.base_deployment_id+' / 候选:'+e.candidate_deployment_id+'</td><td>'+statusBadge(e.status)+'</td><td style="font-size:12px">'+formatTs(e.created_at)+'</td><td><button class="btn btn-sm btn-secondary" onclick="viewEvalSamples('+e.id+')">样本</button></td></tr>';
    });
    contentEl.innerHTML = '<div class="section-header"><h2>评测列表</h2><button class="btn btn-primary" onclick="showEvalCreateModal()">+ 新建评测</button></div><div class="card"><div class="table-wrap"><table><thead><tr><th>ID</th><th>名称</th><th>对比部署</th><th>状态</th><th>创建时间</th><th>操作</th></tr></thead><tbody>'+rows+'</tbody></table></div></div>';
  }).catch(function(){ contentEl.innerHTML = '<div class="empty-state"><p>加载失败</p></div>'; });
};

window.showEvalCreateModal = function() {
  Promise.all([
    apiOk('/api/deployments').catch(function(){ return []; }),
    apiOk('/api/datasets').catch(function(){ return []; })
  ]).then(function(r){
    var deps = r[0], datasets = r[1];
    var depOpts = '';
    (deps||[]).forEach(function(d){ depOpts += '<option value="'+d.id+'">#'+d.id+' '+escapeHtml(d.deployment_name)+' ('+d.status+')</option>'; });
    var dsOpts = '';
    (datasets||[]).forEach(function(ds){ dsOpts += '<option value="'+ds.id+'">#'+ds.id+' '+escapeHtml(ds.name)+'</option>'; });
    openModal('新建评测', '<form id="evalForm"><div class="form-group"><label>评测名称</label><input class="form-input" name="name" required></div><div class="form-group"><label>基线部署</label><select class="form-select" name="baseDeploymentId">'+depOpts+'</select></div><div class="form-group"><label>候选部署</label><select class="form-select" name="candidateDeploymentId">'+depOpts+'</select></div><div class="form-group"><label>数据集</label><select class="form-select" name="datasetVersionId">'+dsOpts+'</select></div><div class="form-group"><label>Judge Base URL (可选)</label><input class="form-input" name="judgeBaseUrl" placeholder="https://judge.example.com/v1"></div><div class="form-group"><label>Judge Model Name (可选)</label><input class="form-input" name="judgeModelName"></div><div class="form-actions"><button type="button" class="btn btn-secondary" onclick="closeModal()">取消</button><button type="submit" class="btn btn-primary">创建评测</button></div></form>');
    $('#evalForm').addEventListener('submit', function(e){
      e.preventDefault();
      var config = {};
      if(this.judgeBaseUrl.value) config.judge = { baseUrl: this.judgeBaseUrl.value, modelName: this.judgeModelName.value || 'gpt-4' };
      var body = { name: this.name.value, baseDeploymentId: parseInt(this.baseDeploymentId.value), candidateDeploymentId: parseInt(this.candidateDeploymentId.value), datasetVersionId: parseInt(this.datasetVersionId.value), config: config };
      apiOk('/api/evaluations', {method:'POST', body:body}).then(function(){
        toast('评测任务已创建', 'success'); closeModal(); navigate('evaluations');
      }).catch(function(e){ toast('创建失败: '+e.message, 'error'); });
    });
  }).catch(function(e){ toast('加载数据失败', 'error'); });
};

window.viewEvalSamples = function(evalId) {
  apiOk('/api/evaluations/'+evalId+'/samples').then(function(samples){
    var rows = '';
    (samples||[]).forEach(function(s){
      rows += '<tr><td>'+s.sample_index+'</td><td>'+escapeHtml(truncate(s.input_text,60))+'</td><td>'+escapeHtml(truncate(s.base_answer,40))+'</td><td>'+escapeHtml(truncate(s.candidate_answer,40))+'</td><td>'+statusBadge(s.human_preference)+' <button onclick="reviewSample('+evalId+','+s.id+')">标注</button> <button onclick="reserveCase('+evalId+','+s.id+')">留作回归</button></td></tr>';
    });
    openModal('评测 #'+evalId+' 样本列表', '<button onclick="researchView(\'evaluation\','+evalId+')">与另一轮评测对比</button> <a download="preference.jsonl" href="/api/evaluations/'+evalId+'/export/preference">下载偏好对</a> · <a download="regression.jsonl" href="/api/evaluations/'+evalId+'/export/regression">下载回归集</a><div class="table-wrap"><table><thead><tr><th>#</th><th>输入</th><th>基线回答</th><th>候选回答</th><th>人工偏好</th></tr></thead><tbody>'+rows+'</tbody></table></div>');
  }).catch(function(e){ toast('加载失败', 'error'); });
};

function runComparison(records) {
  var columns = records.map(function(item) {
    var run = item.run, exp = item.experiment;
    var elapsed = run.finished_at && run.started_at ? Math.round((Date.parse(run.finished_at)-Date.parse(run.started_at))/1000) : null;
    return Object.assign({Run:run.id, 基座模型:exp.base_model, 数据版本:exp.dataset_version_id,
      微调方式:exp.finetuning_type, 耗时秒:elapsed, 峰值显存MB:run.peak_gpu_memory_mb,
      训练损失:run.train_loss, 验证损失:run.eval_loss}, JSON.parse(exp.training_config_json));
  });
  var keys = new Set(columns.flatMap(Object.keys));
  var rows = Array.from(keys, key => '<tr><th>'+escapeHtml(key)+'</th>'+columns.map(c =>
    '<td>'+escapeHtml(String(c[key] ?? '—'))+'</td>').join('')+'</tr>').join('');
  return '<table><thead><tr><th>指标或参数</th><th>第一次</th><th>第二次</th></tr></thead><tbody>'+rows+
    '</tbody></table><details><summary>实际运行配置与关联评测</summary>'+jsonPreview(records,100000)+'</details>';
}

window.researchView = async function(kind, id) {
  var url = kind === 'preview' ? '/api/dataset-versions/'+id+'/preview' : '/api/deployments/'+id+'/health';
  if (kind === 'compare' || kind === 'evaluation') {
    var other = window.prompt(kind === 'compare' ? '输入第二个训练 Run ID' : '输入同一数据版本的评测 ID');
    if (!other || !/^\d+$/.test(other)) return;
    url = (kind === 'compare' ? '/api/training-runs/' : '/api/evaluations/')+id+'/compare/'+other;
  }
  try {
    var value = await apiOk(url);
    openModal({preview:'原始与标准化样本', health:'最近探测', compare:'训练 Run 对比', evaluation:'候选模型 Exact Match 逐样本对比'}[kind],
      kind === 'compare' ? runComparison(value) :
      kind === 'health' && !value.length ? '尚无探测记录' : jsonPreview(value,100000));
  } catch (error) { toast(error.message, 'error'); }
};
window.restartDeployment = async function(id) {
  try {
    await apiOk('/api/deployments/'+id+'/restart', {method:'POST'});
    navigate('models');
  } catch (error) { toast(error.message,'error'); }
};
window.reserveCase = async function(id, sample) {
  try { await apiOk('/api/evaluations/'+id+'/samples/'+sample+'/regression', {method:'POST'}); toast('已留作回归'); }
  catch (error) { toast(error.message,'error'); }
};
window.reviewSample = async function(id, sample) {
  try {
    var samples = await apiOk('/api/evaluations/'+id+'/samples');
    var item = samples.find(row => row.id === sample);
    var metrics = JSON.parse(item.automatic_metrics_json || '{}');
    var detail = {输入:metrics.messages || item.input_text, 参考:item.reference_answer, 基线:item.base_answer, 候选:item.candidate_answer};
    openModal('人工评审', jsonPreview(detail,1000000) + '<div id="review-options"></div>');
    for (var [value,label] of Object.entries({BASE:'基线更好', CANDIDATE:'候选更好', TIE:'持平', BOTH_BAD:'均不合格'})) {
      let preference = value;
      var button = document.createElement('button');
      button.textContent = label;
      button.onclick = async function() {
        try {
          await apiOk('/api/evaluations/'+id+'/samples/'+sample+'/human-review', {method:'POST',body:{preference}});
          viewEvalSamples(id);
        } catch (error) { toast(error.message,'error'); }
      };
      $('#review-options').appendChild(button);
    }
  } catch (error) { toast(error.message,'error'); }
};

// ===== Generic Page Builder =====
function buildPage(title, pageKey, fields, apiPath, columns, rows, transformFn) {
  var html = '<div class="section-header"><h2>'+title+'</h2><button class="btn btn-primary" onclick="showCreateModal(\''+pageKey+'\')">+ 新建</button></div>';
  html += '<div class="card"><div class="table-wrap"><table><thead><tr>';
  columns.forEach(function(c){ html += '<th>'+c+'</th>'; });
  html += '</tr></thead><tbody>'+rows+'</tbody></table></div></div>';
  window['showCreateModal_'+pageKey] = function(){
    var formHtml = '<form id="createForm">';
    fields.forEach(function(f){
      formHtml += '<div class="form-group"><label>'+f.label+(f.hint?' <span class="form-hint">'+f.hint+'</span>':'')+'</label>';
      if (f.type === 'select') {
        formHtml += '<select class="form-select" name="'+f.key+'"'+(f.required?' required':'')+'>';
        (f.options||[]).forEach(function(o){ formHtml += '<option value="'+o+'">'+o+'</option>'; });
        formHtml += '</select>';
      } else if (f.type === 'textarea') {
        formHtml += '<textarea class="form-textarea" name="'+f.key+'"'+(f.required?' required':'')+' rows="3"></textarea>';
      } else {
        formHtml += '<input class="form-input" type="'+f.type+'" name="'+f.key+'"'+(f.required?' required':'')+(f.placeholder?' placeholder="'+f.placeholder+'"':'')+'>';
      }
      formHtml += '</div>';
    });
    formHtml += '<div class="form-actions"><button type="button" class="btn btn-secondary" onclick="closeModal()">取消</button><button type="submit" class="btn btn-primary">创建</button></div></form>';
    openModal('新建', formHtml);
    $('#createForm').addEventListener('submit', function(e){
      e.preventDefault();
      var fd = new FormData(this);
      var body = {};
      fd.forEach(function(v,k){ body[k] = v; });
      if (transformFn) body = transformFn(body);
      apiOk(apiPath, {method:'POST', body:body}).then(function(){
        toast('创建成功', 'success'); closeModal(); navigate(pageKey);
      }).catch(function(e){ toast('创建失败: '+e.message, 'error'); });
    });
  };
  return html;
}

// Override showCreateModal to dispatch
window.showCreateModal = function(pageKey) {
  if (pageKey === 'datasets') {
    var formHtml = '<form id="createForm"><div class="form-group"><label>数据集名称</label><input class="form-input" name="name" required></div><div class="form-group"><label>描述</label><input class="form-input" name="description"></div><div class="form-actions"><button type="button" class="btn btn-secondary" onclick="closeModal()">取消</button><button type="submit" class="btn btn-primary">创建</button></div></form>';
    openModal('新建数据集', formHtml);
    $('#createForm').addEventListener('submit', function(e){
      e.preventDefault();
      apiOk('/api/datasets', {method:'POST', body:{name:this.name.value, description:this.description.value}}).then(function(){
        toast('创建成功', 'success'); closeModal(); navigate('datasets');
      }).catch(function(e){ toast('创建失败: '+e.message, 'error'); });
    });
  } else if (pageKey === 'experiments') {
    var fields = [
      {label:'实验名称', key:'name', type:'text', required:true},
      {label:'描述', key:'description', type:'text', required:false},
      {label:'基座模型', key:'baseModel', type:'text', required:true, hint:'例如 Qwen2.5-7B'},
      {label:'数据集版本 ID', key:'datasetVersionId', type:'number', required:true},
      {label:'微调方式', key:'finetuningType', type:'select', options:['LORA','QLORA','FULL'], required:true},
      {label:'学习率', key:'lr', type:'number', required:true, hint:'0.001'},
      {label:'训练轮数', key:'epochs', type:'number', required:true, hint:'1'},
      {label:'批次大小', key:'batchSize', type:'number', required:true, hint:'1'},
      {label:'梯度累积', key:'gradAcc', type:'number', required:true, hint:'1'},
      {label:'截断长度', key:'cutoffLen', type:'number', required:true, hint:'128'},
      {label:'LoRA Rank', key:'loraRank', type:'number', required:true, hint:'8'},
      {label:'LoRA Alpha', key:'loraAlpha', type:'number', required:true, hint:'16'},
      {label:'分布式策略', key:'distStrategy', type:'select', options:['NONE','ZERO2','ZERO3','ZERO3_OFFLOAD'], required:true},
      {label:'模型 revision（可填提交哈希）', key:'modelRevision', type:'text'},
      {label:'GPU 数量', key:'deviceCount', type:'number', hint:'1'},
      {label:'最大重试', key:'maxRetries', type:'number', required:true, hint:'1'}
    ];
    var formHtml = '<form id="createForm">';
    fields.forEach(function(f){
      formHtml += '<div class="form-group"><label>'+f.label+(f.hint?' <span class="form-hint">'+f.hint+'</span>':'')+'</label>';
      if (f.type === 'select') {
        formHtml += '<select class="form-select" name="'+f.key+'"'+(f.required?' required':'')+'>';
        (f.options||[]).forEach(function(o){ formHtml += '<option value="'+o+'">'+o+'</option>'; });
        formHtml += '</select>';
      } else {
        formHtml += '<input class="form-input" type="'+f.type+'" name="'+f.key+'"'+(f.required?' required':'')+'>';
      }
      formHtml += '</div>';
    });
    formHtml += '<div class="form-actions"><button type="button" class="btn btn-secondary" onclick="closeModal()">取消</button><button type="submit" class="btn btn-primary">创建</button></div></form>';
    openModal('新建实验', formHtml);
    $('#createForm').addEventListener('submit', function(e){
      e.preventDefault();
      var body = {
        name: this.name.value,
        description: this.description.value,
        baseModel: this.baseModel.value,
        datasetVersionId: parseInt(this.datasetVersionId.value),
        finetuningType: this.finetuningType.value,
        trainingConfig: {
          modelRevision: this.modelRevision.value || null,
          deviceCount: Number(this.deviceCount.value || 1),
          learningRate: parseFloat(this.lr.value)||0.001,
          numTrainEpochs: parseFloat(this.epochs.value)||1,
          perDeviceTrainBatchSize: parseInt(this.batchSize.value)||1,
          gradientAccumulationSteps: parseInt(this.gradAcc.value)||1,
          cutoffLen: parseInt(this.cutoffLen.value)||128,
          loraRank: parseInt(this.loraRank.value)||8,
          loraAlpha: parseInt(this.loraAlpha.value)||16,
          loraDropout: 0.1,
          loraTarget: 'all',
          gradientCheckpointing: true,
          bf16: false,
          distributedStrategy: this.distStrategy.value,
          maxRetries: parseInt(this.maxRetries.value)||1
        }
      };
      apiOk('/api/experiments', {method:'POST', body:body}).then(function(){
        toast('实验已创建', 'success'); closeModal(); navigate('experiments');
      }).catch(function(e){ toast('创建失败: '+e.message, 'error'); });
    });
  } else if (pageKey === 'users') {
    var formHtml = '<form id="createForm"><div class="form-group"><label>用户名</label><input class="form-input" name="username" required></div><div class="form-group"><label>显示名称</label><input class="form-input" name="displayName" required></div><div class="form-group"><label>邮箱</label><input class="form-input" type="email" name="email"></div><div class="form-actions"><button type="button" class="btn btn-secondary" onclick="closeModal()">取消</button><button type="submit" class="btn btn-primary">创建</button></div></form>';
    openModal('新建用户', formHtml);
    $('#createForm').addEventListener('submit', function(e){
      e.preventDefault();
      apiOk('/api/users', {method:'POST', body:{username:this.username.value, displayName:this.displayName.value, email:this.email.value}}).then(function(){
        toast('用户已创建', 'success'); closeModal(); navigate('users');
      }).catch(function(e){ toast('创建失败: '+e.message, 'error'); });
    });
  }
};

// ===== Init =====
function init() {
  userIdInput.addEventListener('change', function(){ state.userId = parseInt(this.value) || 1; });
  navigate('dashboard');
}

// Expose navigate globally for inline onclick handlers
window.navigate = navigate;
window.closeModal = closeModal;

document.addEventListener('DOMContentLoaded', init);

})();

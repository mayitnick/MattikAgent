'use strict';
const q=id=>document.getElementById(id);
let token='',selected='',timer=null,current=null,loading=false,generation=0,session=false;
const names={'task.started':'Начало задачи','task.ended':'Итог задачи','context.initial_budget':'Состав начального контекста','llm.request':'Запрос модели','llm.attempt':'Попытка шлюза','llm.response':'Ответ шлюза','llm.error':'Ошибка шлюза','tool.execution':'Инструмент','tool.batch.rejected':'Пакет действий отклонён','loop.detected':'Защита от цикла','task.waiting_provider':'Ожидание повторной попытки','task.model_limits':'Лимиты модели','economy.pruned':'Сокращение контекста','smart.compact':'Сжатие истории','context.shape':'Структура сообщений'};
const states={DONE:'Завершена',PAUSED:'Приостановлена',WAITING_VERIFICATION:'Ожидает проверки',STOPPED:'Остановлена',ERROR:'Ошибка',LIMITED:'Ограничение',ABANDONED_ON_SHUTDOWN:'Остановлена сервером',RUNNING:'В работе'};
const reasons={normal:'Завершено',loop_no_progress:'Нет прогресса',soft_stop:'Мягкая остановка',provider:'Провайдер',gameplay_verification_pending:'Нужен тест в игре',gameplay_admin_confirmed:'Подтверждено администратором',no_progress_stop:'Повтор без прогресса',no_progress_warning:'Повтор действий',batch_rejected:'Некорректный пакет',budget_tokens:'Лимит токенов',quota_budget:'Квота',budget_time:'Лимит времени',budget_tools:'Лимит инструментов',budget_model_calls:'Лимит модели'};
const num=v=>typeof v==='number'?v.toLocaleString('ru-RU'):'—';
function node(tag,text,cls){const n=document.createElement(tag);if(text!==undefined)n.textContent=text;if(cls)n.className=cls;return n;}
function status(text,cls=''){q('connection').textContent=text;q('connection').className='status '+cls;}
function reset(){generation++;token='';session=false;current=null;selected='';clearInterval(timer);q('dashboard').hidden=true;q('login').closest('section').hidden=false;q('token').value='';q('timeline').replaceChildren();q('task-list').replaceChildren();q('budget').replaceChildren();status('Не подключено');}
async function refresh(){if((!token&&!session)||loading)return;loading=true;const g=generation;try{
 const r=await fetch('/api/events',{headers:token?{Authorization:'Bearer '+token}:{},cache:'no-store',credentials:'same-origin'});
 if(g!==generation)return;if(r.status===401){const manual=Boolean(token);reset();status(manual?'Неверный ключ':'Требуется вход',manual?'error':'');return;}if(!r.ok)throw Error();
 const data=await r.json();if(g!==generation)return;current=data;q('dashboard').hidden=false;q('login').closest('section').hidden=true;status('Подключено','online');render();
 }catch(e){if(g===generation)status('Нет связи с панелью','error');}finally{loading=false;}}
q('login').addEventListener('submit',e=>{e.preventDefault();generation++;token=q('token').value; q('token').value='';clearInterval(timer);refresh();timer=setInterval(refresh,2000);});
q('disconnect').addEventListener('click',()=>{if(session)fetch('/api/logout',{method:'POST',credentials:'same-origin'}).catch(()=>{});reset();});q('refresh').addEventListener('click',refresh);
let pairTimer=null;
q('pair-start').addEventListener('click',async()=>{
 clearInterval(pairTimer);q('pair-start').disabled=true;
 try{
  const res=await fetch('/api/pair',{method:'POST',credentials:'same-origin',cache:'no-store'});
  if(!res.ok)throw Error();
  const data=await res.json();q('pair-info').hidden=false;
  q('pair-command').textContent='/agent webpanel approve '+data.code;
  q('pair-status').textContent='Ожидаем подтверждение (90 секунд)…';
  pairTimer=setInterval(async()=>{
   try{
    const reply=await fetch('/api/pair/status',{method:'POST',credentials:'same-origin',cache:'no-store'});
    if(reply.status===202)return;
    clearInterval(pairTimer);q('pair-start').disabled=false;
    if(reply.status!==204){q('pair-status').textContent='Код истёк. Получите новый.';return;}
    q('pair-info').hidden=true;session=true;refresh();clearInterval(timer);timer=setInterval(refresh,2000);
   }catch(e){clearInterval(pairTimer);q('pair-start').disabled=false;q('pair-status').textContent='Связь потеряна. Получите новый код.';}
  },1500);
 }catch(e){q('pair-start').disabled=false;status('Не удалось получить код. Повторите позже.','error');}
});
// Check for a still valid, HttpOnly paired session.
session=true;refresh();timer=setInterval(refresh,2000);
function select(id){selected=id;render();}
function render(){
 const events=current.events,groups=new Map();
 for(const event of events){let id=event.data.task_id;if(!groups.has(id))groups.set(id,{rows:[],state:'RUNNING'});let g=groups.get(id);g.rows.push(event);if(event.event==='task.started')g.state='RUNNING';if(event.event==='task.ended')g.state=event.data.status||'ERROR';}
 if(selected&&!groups.has(selected))selected='';
 q('tasks').textContent=num(groups.size);q('event-count').textContent=num(events.length);q('errors').textContent=num(events.filter(e=>e.event==='llm.error').length);
 q('retention').textContent=num(current.ttl_seconds)+' сек.';
 const list=document.createDocumentFragment(),all=node('button','Все задачи','task'+(selected?'':' selected'));all.addEventListener('click',()=>select(''));list.append(all);
 for(const [id,g] of [...groups.entries()].reverse()){let b=node('button',undefined,'task'+(selected===id?' selected':''));b.append(node('span',id.slice(0,8)+'…'),node('small',(states[g.state]||g.state)+' · '+g.rows.length+' событий'));b.setAttribute('aria-label',id+' '+(states[g.state]||g.state));b.addEventListener('click',()=>select(id));list.append(b);}
 q('task-list').replaceChildren(list);
 q('task-title').textContent=selected?'Задача '+selected.slice(0,8)+'…':'Все задачи';
 const visible=selected?groups.get(selected).rows:events;
 const budget=[...visible].reverse().find(x=>x.event==='context.initial_budget');
 q('context').hidden=!budget;
 if(budget){const d=budget.data,labels=[['system_policy','Политика'],['skill_index','Скиллы'],['operator_instructions','Инструкции'],['server_context','Контекст сервера'],['history_json','Диалог'],['current_goal','Задача'],['project_recall','Память проекта'],['external_recall','Внешние сведения'],['tool_schema_json','Схемы инструментов']];
 const max=Math.max(1,...labels.map(([key])=>d[key+'_estimated_tokens']||0));const frag=document.createDocumentFragment();
 for(const [key,label] of labels){let n=d[key+'_estimated_tokens']||0,row=node('div',undefined,'bar-row'),track=node('div',undefined,'bar-track'),fill=node('span',undefined,'bar-fill');
 // CSP forbids inline styles: use native progress element with accessible label instead.
 const prog=document.createElement('progress');prog.value=n;prog.max=max;prog.setAttribute('aria-label',label+' '+n+' оценочных токенов');
 row.append(node('span',label),prog,node('span',num(n),'bar-n'));frag.append(row);}
 frag.append(node('p','Оценка токенов, не фактический расход шлюза.'));q('budget').replaceChildren(frag);}
 const frag=document.createDocumentFragment();if(!visible.length)frag.append(node('p','Пока нет событий. Запустите задачу обычным способом.','empty'));
 for(const event of [...visible].reverse()){
 const d=event.data,warning=event.event==='loop.detected'||event.event==='task.waiting_provider'||d.status==='PAUSED',err=event.event==='llm.error'||d.status==='ERROR'||(typeof d.status==='number'&&d.status>=400);
 const row=node('div',undefined,'event'+(err?' error':warning?' warn':'')),body=node('div'),heading=names[event.event]||'Событие';
 let suffix=d.tool?' · '+d.tool:typeof d.status==='number'?' · HTTP '+d.status:states[d.status]?' · '+states[d.status]:'';
 let meta=[selected?'':d.task_id?.slice(0,8),d.iteration!==undefined?'Шаг '+d.iteration:'',d.attempt!==undefined?'Попытка '+d.attempt:'',d.duration_ms!==undefined?num(d.duration_ms)+' мс':'',d.reason?(reasons[d.reason]||d.reason):'',d.error_code||'',d.delay_ms!==undefined?'Пауза '+num(d.delay_ms)+' мс':'',d.success!==undefined?(d.executed===false?'Не выполнен':d.success?'Успех инструмента':'Не подтверждено'):'',d.estimated_input_tokens!==undefined?'Вход ≈'+num(d.estimated_input_tokens):'',d.prompt_tokens!==undefined?'Вход '+num(d.prompt_tokens)+' / выход '+num(d.completion_tokens):'',d.result_chars!==undefined?num(d.result_chars)+' символов результата':'',d.output_content_chars!==undefined?'Ответ '+num(d.output_content_chars)+' симв.':'',d.output_tool_calls!==undefined?'Вызовов '+num(d.output_tool_calls):'',event.event==='context.shape'?'system '+num(d.system_chars)+' · user '+num(d.user_chars)+' · assistant '+num(d.assistant_chars)+' · tool '+num(d.tool_chars)+' символов':''].filter(Boolean).join(' · ');
 body.append(node('strong',heading+suffix),node('p',meta));const time=node('time',new Date(event.timestamp).toLocaleTimeString('ru-RU'));time.dateTime=event.timestamp;row.append(time,body);frag.append(row);}
 q('timeline').replaceChildren(frag);
}

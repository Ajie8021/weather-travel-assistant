(() => {
  'use strict';

  const form = document.querySelector('#chat-form');
  const input = document.querySelector('#chat-input');
  const messages = document.querySelector('#chat-messages');
  const results = document.querySelector('#result-area');
  const status = document.querySelector('#agent-status');
  const send = form.querySelector('button[type="submit"]');
  const newSessionButton = document.querySelector('#new-session');
  const promptButtons = [...document.querySelectorAll('[data-prompt]')];

  let sessionId = sessionStorage.getItem('travel-agent-session') || null;
  let busy = false;
  let previousPlan = null;
  let lastFailedRequest = null;

  const toolLabels = {
    search_city: '地点搜索',
    get_weather: '天气查询',
    generate_travel_plan: '行程生成',
    generate_real_travel_plan: '真实行程生成',
    modify_travel_plan: '计划修改',
    modify_real_travel_plan: '真实计划修改',
    check_weather_conflicts: '天气风险检查',
    search_attractions: '景点搜索',
    plan_route: '路线规划'
  };

  function el(tag, className, text) {
    const node = document.createElement(tag);
    if (className) node.className = className;
    if (text != null) node.textContent = String(text);
    return node;
  }

  function hasValue(value) {
    return value !== null && value !== undefined && value !== '';
  }

  function displayValue(value, suffix = '') {
    return hasValue(value) ? `${value}${suffix}` : '暂无数据';
  }

  function appendInlineMarkdown(parent, text) {
    const tokenPattern = /(\*\*[^*\n]+?\*\*|\*[^*\n]+?\*|`[^`\n]+`)/g;
    let cursor = 0;
    for (const match of String(text || '').matchAll(tokenPattern)) {
      if (match.index > cursor) parent.append(document.createTextNode(text.slice(cursor, match.index)));
      const token = match[0];
      const node = el(token.startsWith('**') ? 'strong' : token.startsWith('`') ? 'code' : 'em');
      node.textContent = token.startsWith('**') ? token.slice(2, -2) : token.slice(1, -1);
      parent.append(node);
      cursor = match.index + token.length;
    }
    if (cursor < String(text || '').length) parent.append(document.createTextNode(text.slice(cursor)));
  }

  function renderMarkdown(target, markdown) {
    const fragment = document.createDocumentFragment();
    let paragraph = null;
    let list = null;
    String(markdown || '').replace(/\r\n?/g, '\n').split('\n').forEach((line) => {
      if (!line.trim()) {
        paragraph = null;
        list = null;
        return;
      }
      const heading = line.match(/^\s{0,3}(#{1,3})\s+(.+)$/);
      const orderedItem = line.match(/^\s*\d+[.)]\s+(.+)$/);
      const unorderedItem = line.match(/^\s*[-*+]\s+(.+)$/);
      if (heading) {
        paragraph = null;
        list = null;
        const title = el(heading[1].length === 1 ? 'h3' : 'h4');
        appendInlineMarkdown(title, heading[2]);
        fragment.append(title);
        return;
      }
      if (orderedItem || unorderedItem) {
        paragraph = null;
        const tagName = orderedItem ? 'ol' : 'ul';
        if (!list || list.tagName.toLowerCase() !== tagName) {
          list = el(tagName);
          fragment.append(list);
        }
        const item = el('li');
        appendInlineMarkdown(item, (orderedItem || unorderedItem)[1]);
        list.append(item);
        return;
      }
      list = null;
      if (!paragraph) {
        paragraph = el('p');
        fragment.append(paragraph);
      } else {
        paragraph.append(el('br'));
      }
      appendInlineMarkdown(paragraph, line);
    });
    target.replaceChildren(fragment);
  }

  function addMessage(role, text, pending = false) {
    const article = el('article', `message ${role === 'user' ? 'user-message' : 'assistant-message'}`);
    const avatar = el('span', 'message-avatar', role === 'user' ? '我' : 'W');
    const body = el('div', 'message-body');
    const messageText = el('div', pending ? 'typing' : '', text);
    body.append(messageText);
    article.append(avatar, body);
    messages.append(article);
    messages.scrollTop = messages.scrollHeight;
    return { article, body, messageText };
  }

  function field(label, value, suffix = '') {
    const box = el('div', 'weather-fact');
    box.append(el('small', '', label), el('strong', '', displayValue(value, suffix)));
    return box;
  }

  function normalizePeriod(value) {
    const text = String(value || '').trim();
    if (/上午|早上|早晨|morning/i.test(text)) return '上午';
    if (/下午|午后|afternoon/i.test(text)) return '下午';
    if (/晚上|晚间|夜晚|evening|night/i.test(text)) return '晚间';
    return text || '其他时段';
  }

  function scheduleRows(plan) {
    if (Array.isArray(plan.schedule) && plan.schedule.length) {
      return plan.schedule.map((item, index) => {
        if (typeof item === 'string') return { period: index === 0 ? '上午' : index === 1 ? '下午' : '晚间', text: item };
        const period = item.period || item.time || item.timeSlot || item.label;
        const attraction = item.attraction && typeof item.attraction === 'object'
          ? item.attraction
          : item.attraction || item.poi || item.place;
        const activity = item.activity || item.description || item.name || (typeof attraction === 'string' ? attraction : attraction?.name);
        return {
          period: normalizePeriod(period),
          text: activity || item.title || item.content,
          attraction,
          location: item.location || item.address || attraction?.address,
          source: item.source || attraction?.source,
          poiId: item.poiId || item.poiid || attraction?.poiId || attraction?.poiid
        };
      });
    }
    return [
      ['上午', plan.morningActivity],
      ['下午', plan.afternoonActivity],
      ['晚间', plan.eveningActivity]
    ].map(([period, text]) => ({ period, text }));
  }

  function signature(row) {
    if (!row) return '';
    return [row.text, row.attraction?.name, row.poiId, row.location].filter(hasValue).join('|');
  }

  function conflictText(conflict) {
    if (typeof conflict === 'string') return conflict;
    if (!conflict || typeof conflict !== 'object') return '检测到天气风险，请谨慎安排行程。';
    return [
      conflict.period && `【${conflict.period}】`,
      conflict.type || conflict.level,
      conflict.reason || conflict.description || conflict.message,
      conflict.suggestion && `建议：${conflict.suggestion}`
    ].filter(hasValue).join(' ') || '检测到天气风险，请谨慎安排行程。';
  }

  function routeValue(route, keys) {
    for (const key of keys) {
      if (hasValue(route?.[key])) return route[key];
    }
    return null;
  }

  function renderRoutes(plan) {
    if (!Array.isArray(plan.routes) || !plan.routes.length) return null;
    const wrapper = el('section', 'plan-section');
    wrapper.append(el('h3', '', '景点间交通'));
    const list = el('div', 'route-list');
    plan.routes.forEach((route) => {
      if (!route || typeof route !== 'object') return;
      const item = el('article', 'route-item');
      const endpoints = [
        routeValue(route, ['origin', 'from', 'originName']),
        routeValue(route, ['destination', 'to', 'destinationName'])
      ].filter(hasValue).join(' → ');
      const distance = routeValue(route, ['distance', 'distanceMeters']);
      const duration = routeValue(route, ['duration', 'durationSeconds']);
      const meta = [
        routeValue(route, ['mode', 'travelMode']) && `方式：${routeValue(route, ['mode', 'travelMode'])}`,
        distance != null && `距离：${distance}${route.distanceUnit || ''}`,
        duration != null && `耗时：${duration}${route.durationUnit || ''}`
      ].filter(hasValue).join(' · ');
      item.append(el('strong', '', endpoints || '路线信息'), el('p', '', meta || '距离或耗时暂无数据'));
      const source = route.source || route.provider;
      if (source) item.append(el('small', '', `来源：${source}`));
      list.append(item);
    });
    if (!list.children.length) return null;
    wrapper.append(list);
    return wrapper;
  }

  function renderAttractions(plan) {
    if (!Array.isArray(plan.attractions) || !plan.attractions.length) return null;
    const wrapper = el('section', 'plan-section');
    wrapper.append(el('h3', '', '真实景点'));
    const list = el('div', 'attraction-list');
    plan.attractions.forEach((attraction) => {
      const data = typeof attraction === 'string' ? { name: attraction } : attraction;
      if (!data) return;
      const item = el('article', 'attraction-item');
      item.append(el('strong', '', displayValue(data.name || data.title)));
      const address = data.address || data.location;
      if (address) item.append(el('p', '', address));
      const details = [data.poiId || data.poiid, data.source].filter(hasValue);
      if (details.length) item.append(el('small', '', details.join(' · ')));
      list.append(item);
    });
    if (!list.children.length) return null;
    wrapper.append(list);
    return wrapper;
  }

  function renderPlan(plan, planResult) {
    const card = el('article', 'agent-card plan-agent-card');
    const heading = el('div', 'agent-card-heading');
    const title = el('h2', '', `${plan.city || '出行计划'}${plan.date ? ` · ${plan.date}` : ''}`);
    const badge = el('span', 'plan-status-badge', planResult?.needConfirm ? '待确认调整' : '当前计划');
    heading.append(title, badge);
    card.append(heading, el('p', 'agent-weather-summary', plan.weatherSummary || planResult?.reply || '天气信息不足，请以最新预报为准。'));

    const currentRows = scheduleRows(plan);
    const oldRows = previousPlan ? scheduleRows(previousPlan) : [];
    const oldByPeriod = new Map(oldRows.map((row) => [row.period, row]));
    const changedPeriods = [];
    const timeline = el('div', 'agent-timeline');
    currentRows.forEach((row) => {
      const oldRow = oldByPeriod.get(row.period);
      const changed = Boolean(oldRow && signature(oldRow) !== signature(row));
      if (changed) changedPeriods.push(row.period);
      const rowNode = el('section', changed ? 'is-changed' : '');
      const content = el('div', 'timeline-content');
      if (changed) content.append(el('span', 'change-badge', '本次已调整'));
      content.append(el('p', '', row.text || '暂无安排'));
      const location = row.location || (typeof row.attraction === 'object' ? row.attraction?.address : '');
      if (location) content.append(el('small', '', location));
      const poiId = row.poiId || (typeof row.attraction === 'object' ? row.attraction?.poiId || row.attraction?.poiid : '');
      if (poiId) content.append(el('small', '', `地点编号：${poiId}`));
      const source = row.source || (typeof row.attraction === 'object' ? row.attraction?.source : '');
      if (source) content.append(el('small', '', `来源：${source}`));
      rowNode.append(el('b', '', row.period), content);
      timeline.append(rowNode);
    });
    card.append(timeline);
    if (changedPeriods.length) card.append(el('p', 'plan-diff-note', `本次仅调整：${[...new Set(changedPeriods)].join('、')}；其余时段保持不变。`));

    const routes = renderRoutes(plan);
    if (routes) card.append(routes);
    const attractions = renderAttractions(plan);
    if (attractions) card.append(attractions);
    const advice = plan.clothingAdvice || plan.advice;
    if (advice) card.append(el('p', 'agent-advice', `穿衣建议：${advice}`));

    const lists = el('div', 'agent-plan-lists');
    [['随身物品', plan.itemsToPack], ['出行提醒', plan.warnings]].forEach(([label, values]) => {
      const section = el('section');
      section.append(el('b', '', label));
      const list = el('ul');
      (Array.isArray(values) ? values : []).forEach((item) => list.append(el('li', '', typeof item === 'object' ? item.message || item.reason || JSON.stringify(item) : item)));
      if (!list.children.length) list.append(el('li', '', '暂无'));
      section.append(list);
      lists.append(section);
    });
    card.append(lists);
    return card;
  }

  function renderConfirmation(planResult) {
    const conflicts = Array.isArray(planResult?.conflicts) ? planResult.conflicts : [];
    const box = el('section', 'risk-confirmation');
    const heading = el('div', 'risk-heading');
    heading.append(el('span', 'risk-icon', '!'), el('div', '', '检测到出行风险，请确认是否调整'));
    box.append(heading);
    const list = el('ul', 'risk-list');
    conflicts.forEach((conflict) => list.append(el('li', '', conflictText(conflict))));
    if (!list.children.length) list.append(el('li', '', '当前计划存在天气风险，请确认后再继续。'));
    box.append(list);
    const actions = el('div', 'risk-actions');
    const confirm = el('button', 'primary-button', '确认调整');
    const dismiss = el('button', 'secondary-button', '暂不调整');
    confirm.type = 'button';
    dismiss.type = 'button';
    confirm.addEventListener('click', () => submitMessage('确认调整'));
    dismiss.addEventListener('click', () => submitMessage('暂不调整'));
    actions.append(confirm, dismiss);
    box.append(actions);
    return box;
  }

  function renderToolCalls(payload, target) {
    if (!Array.isArray(payload.toolCalls) || !payload.toolCalls.length) return;
    const log = el('div', 'tool-call-log');
    payload.toolCalls.forEach((call) => {
      const failed = call.status === 'FAILED';
      const item = el('span', failed ? 'tool-call-failed' : 'tool-call-success');
      item.textContent = `${failed ? '!' : '✓'} ${toolLabels[call.name] || call.name}${failed && call.detail ? `：${call.detail}` : ''}`;
      log.append(item);
    });
    target.append(log);
  }

  function renderCards(payload) {
    const planResult = payload.planResult || null;
    const plan = planResult?.plan || payload.travelPlan || null;
    previousPlan = plan;
    results.replaceChildren();

    if (payload.weather) {
      const weather = payload.weather;
      const card = el('article', 'agent-card weather-agent-card');
      const heading = el('div', 'agent-card-heading');
      heading.append(el('h2', '', `${weather.city || '天气'} · ${weather.date || ''}`), el('span', '', weather.source || '天气查询'));
      const facts = el('div', 'agent-weather-facts');
      facts.append(
        field('天气代码', weather.weatherCode),
        field('最高温', weather.maxTemp, ' °C'),
        field('最低温', weather.minTemp, ' °C'),
        field('降水概率', weather.precipitationProbability, '%'),
        field('降水量', weather.precipitation, ' mm'),
        field('最大风速', weather.windSpeed, ' km/h')
      );
      card.append(heading, facts);
      results.append(card);
    }

    if (plan) results.append(renderPlan(plan, planResult));
    if (planResult?.needConfirm) results.append(renderConfirmation(planResult));

    if (payload.status === 'FAILED') {
      const error = el('div', 'inline-error');
      error.append(el('strong', '', '本次请求未完成'), el('p', '', payload.reply || '服务暂时不可用，请稍后重试。'));
      const retry = el('button', 'secondary-button retry-button', '重试上一条消息');
      retry.type = 'button';
      retry.addEventListener('click', () => {
        if (lastFailedRequest) submitRequest(lastFailedRequest.message, true);
      });
      error.append(retry);
      results.append(error);
    }

    if (!results.children.length) results.append(el('div', 'empty-result', '暂时没有可展示的结果，可以继续补充目的地、日期或偏好。'));
  }

  function setBusy(value) {
    busy = value;
    form.classList.toggle('is-loading', value);
    form.setAttribute('aria-busy', String(value));
    send.disabled = value;
    newSessionButton.disabled = value;
    promptButtons.forEach((button) => { button.disabled = value; });
    results.querySelectorAll('button').forEach((button) => { button.disabled = value; });
  }

  async function requestChat(message) {
    const response = await fetch('/api/chat', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ sessionId, message })
    });
    let payload;
    try {
      payload = await response.json();
    } catch {
      throw new Error('服务返回格式异常，请稍后重试。');
    }
    if (!response.ok) throw new Error(payload.message || payload.reply || '请求失败，请稍后重试。');
    return payload;
  }

  function applyPayload(payload, pending) {
    sessionId = payload.sessionId || sessionId;
    if (sessionId) sessionStorage.setItem('travel-agent-session', sessionId);
    renderMarkdown(pending.messageText, payload.reply || '我暂时没有生成回复，请再试一次。');
    pending.messageText.classList.remove('typing');
    renderToolCalls(payload, pending.body);
    renderCards(payload);
    const successfulCalls = (payload.toolCalls || []).filter((call) => call.status === 'SUCCESS');
    const failedCalls = (payload.toolCalls || []).filter((call) => call.status === 'FAILED');
    status.textContent = failedCalls.length
      ? '部分工具调用失败'
      : payload.status === 'NEEDS_INPUT'
        ? '等待你确认'
        : payload.status === 'FAILED'
          ? '本次请求未完成'
          : successfulCalls.length
            ? `已执行 ${successfulCalls.length} 次工具调用`
            : '已回复';
    if (!failedCalls.length && payload.status !== 'FAILED') lastFailedRequest = null;
  }

  async function submitMessage(text) {
    const message = String(text || '').trim();
    if (!message || busy) return;
    lastFailedRequest = { message };
    addMessage('user', message);
    input.value = '';
    const pending = addMessage('assistant', '正在理解你的需求并准备查询…', true);
    setBusy(true);
    status.textContent = '正在处理';
    try {
      applyPayload(await requestChat(message), pending);
    } catch (error) {
      pending.messageText.textContent = error.message || '网络暂时不可用，请稍后重试。';
      pending.messageText.classList.remove('typing');
      status.textContent = '本次请求未完成';
      const retry = el('button', 'message-retry', '重试');
      retry.type = 'button';
      retry.addEventListener('click', () => {
        retry.remove();
        submitRequest(message, true);
      });
      pending.body.append(retry);
    } finally {
      setBusy(false);
      input.focus();
    }
  }

  async function submitRequest(message) {
    if (!message || busy) return;
    const pending = addMessage('assistant', '正在重新处理上一条请求…', true);
    setBusy(true);
    status.textContent = '正在重试';
    try {
      applyPayload(await requestChat(message), pending);
    } catch (error) {
      pending.messageText.textContent = error.message || '重试失败，请稍后再试。';
      pending.messageText.classList.remove('typing');
      status.textContent = '重试失败';
    } finally {
      setBusy(false);
      input.focus();
    }
  }

  async function resetSession() {
    if (busy) return;
    setBusy(true);
    status.textContent = '正在开始新会话';
    try {
      if (sessionId) {
        const payload = await requestChat('/reset');
        sessionId = payload.sessionId || sessionId;
        if (sessionId) sessionStorage.setItem('travel-agent-session', sessionId);
      }
      sessionId = sessionId || `web-${Date.now()}-${Math.random().toString(36).slice(2, 8)}`;
      sessionStorage.setItem('travel-agent-session', sessionId);
      previousPlan = null;
      lastFailedRequest = null;
      results.replaceChildren();
      messages.replaceChildren();
      const welcome = addMessage('assistant', '');
      renderMarkdown(welcome.messageText, '已开始新会话。告诉我目的地和日期，就可以查天气或生成行程。');
      status.textContent = '等待你的消息';
      input.value = '';
    } catch (error) {
      status.textContent = '新会话创建失败';
      addMessage('assistant', error.message || '新会话创建失败，请重试。');
    } finally {
      setBusy(false);
      input.focus();
    }
  }

  form.addEventListener('submit', (event) => {
    event.preventDefault();
    submitMessage(input.value);
  });
  input.addEventListener('keydown', (event) => {
    if (event.key === 'Enter' && !event.shiftKey) {
      event.preventDefault();
      form.requestSubmit();
    }
  });
  promptButtons.forEach((button) => button.addEventListener('click', () => submitMessage(button.dataset.prompt)));
  newSessionButton.addEventListener('click', resetSession);
})();

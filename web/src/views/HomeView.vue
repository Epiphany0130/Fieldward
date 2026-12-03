<script setup lang="ts">
import { ref } from 'vue'
import { RouterLink } from 'vue-router'

const previews = [
  {
    tab: '能力诊断', title: '项目能力诊断', caption: '图书借阅系统 · Java 后端方向',
    value: '2/3', valueLabel: '已验证模块', progress: 67,
    rows: [
      { label: '接口设计', detail: '能说明借阅接口的校验与错误处理', state: '已验证', tone: 'mint' },
      { label: '数据建模', detail: '能解释书目与借阅记录的关联', state: '已验证', tone: 'mint' },
      { label: '查询优化', detail: '还需验证联合索引的使用条件', state: '待验证', tone: 'peach' }
    ], next: '查看对应学习路线'
  },
  {
    tab: '学习路线', title: '我的学习路线', caption: '图书借阅系统 · 查询优化',
    value: '1/3', valueLabel: '学习进度', progress: 33,
    rows: [
      { label: '理解索引', detail: '从读者编号和借阅日期开始', state: '已学完', tone: 'mint' },
      { label: '动手练习', detail: '为借阅记录设计一条联合索引', state: '进行中', tone: 'lilac' },
      { label: '独立核验', detail: '换一个查询场景，解释索引选择', state: '待开始', tone: 'neutral' }
    ], next: '查看岗位匹配'
  },
  {
    tab: '岗位匹配', title: '后端开发实习生', caption: '示例岗位 · 技术要求匹配',
    value: '68%', valueLabel: '示例匹配度', progress: 68,
    rows: [
      { label: '接口开发', detail: '借阅接口有项目和诊断证据', state: '匹配', tone: 'mint' },
      { label: '关系数据库', detail: '数据建模已在诊断中验证', state: '匹配', tone: 'mint' },
      { label: 'SQL 优化', detail: '需要补充查询性能分析的证据', state: '待补充', tone: 'peach' }
    ], next: '回看能力诊断'
  }
]
const selected = ref(0)
const steps = [
  { title: '从简历出发', text: '上传已有简历，或只填姓名和学校。还没想好求职方向，也可以先和 Mentor 聊聊。', icon: 'paper' },
  { title: '跟 Mentor 学', text: '在对话里验证项目能力，按自己的节奏讲练，再用一道新题检验掌握程度。', icon: 'path' },
  { title: '带着证据求职', text: '在岗位市场查看匹配依据，围绕目标岗位模拟面试，到企业官网投递。', icon: 'target' }
]
</script>

<template>
  <main id="main" class="home" tabindex="-1">
    <section class="hero" aria-labelledby="hero-title">
      <div class="hero-copy">
        <p class="audience"><span aria-hidden="true"></span> 实习与校招 · AI 求职导师</p>
        <h1 id="hero-title">从一份简历，<br>找到你的<em>下一步。</em></h1>
        <p class="hero-description">让 Mentor 读懂你的项目经历，陪你补齐技能、练习面试，找到与你的能力相匹配的岗位。</p>
        <div class="hero-actions">
          <RouterLink class="start-link" :to="{name:'register'}">开始求职诊断 <span aria-hidden="true">↗</span></RouterLink>
          <a href="#preview" class="preview-link">体验示例 <span aria-hidden="true">↓</span></a>
        </div>
      </div>

      <section id="preview" class="preview-stage" aria-label="可交互的示例工作台" tabindex="-1">
        <div class="preview-window">
          <div class="window-bar">
            <span class="window-dots" aria-hidden="true"><i></i><i></i><i></i></span>
            <span>Fieldward <span class="slash">/</span> 示例工作台</span>
          </div>
          <div class="preview-tabs" role="group" aria-label="切换示例">
            <button v-for="(item, index) in previews" :key="item.tab" type="button" :aria-pressed="selected === index" @click="selected = index">{{ item.tab }}</button>
          </div>
          <div class="preview-content" aria-live="polite">
            <div class="report-head">
              <div><p class="report-caption">{{ previews[selected].caption }}</p><h2>{{ previews[selected].title }}</h2></div>
              <div class="gauge" :style="{'--progress': previews[selected].progress + '%'}"><strong>{{ previews[selected].value }}</strong><span>{{ previews[selected].valueLabel }}</span></div>
            </div>
            <ul class="evidence">
              <li v-for="row in previews[selected].rows" :key="row.label">
                <div><strong>{{ row.label }}</strong><small>{{ row.detail }}</small></div>
                <span :class="['sample-state',row.tone]">{{ row.state }}</span>
              </li>
            </ul>
          </div>
          <button class="preview-next" type="button" @click="selected = (selected + 1) % previews.length">{{ previews[selected].next }} <span aria-hidden="true">→</span></button>
        </div>
      </section>
    </section>
    <section id="journey" class="journey" aria-labelledby="journey-title">
      <h2 id="journey-title">循职怎么陪你准备求职</h2>
      <div class="journey-steps">
        <article v-for="step in steps" :key="step.title">
          <span :class="['step-icon',step.icon]" aria-hidden="true"><i></i></span>
          <div><h3>{{ step.title }}</h3><p>{{ step.text }}</p></div>
        </article>
      </div>
    </section>
  </main>
</template>

<style scoped>
.home { --display: 'Songti SC', 'STSong', 'Noto Serif CJK SC', Georgia, serif; }
.hero, .journey { width:min(calc(100% - 4rem),72rem); margin-inline:auto; }
.hero { min-height: min(710px,80vh); padding: clamp(3.5rem,7vw,6.7rem) 0; display:grid; grid-template-columns:1.03fr 1fr; align-items:center; gap:clamp(2rem,5.8vw,6rem); }
.audience { display:inline-flex; align-items:center; gap:.52rem; font-size:.8rem; letter-spacing:.06em; font-weight:650; color:#514669; }
.audience span { width:.58rem; height:.58rem; border-radius:50%; background:#9371de; box-shadow:0 0 0 4px #e9ddf5; margin:.25rem; }
.hero h1 { font:700 clamp(2.65rem,4.8vw,4.65rem)/1.25 var(--display); letter-spacing:-.055em; margin:1.35rem 0; }
.hero h1 em { font-style:normal; color:#7150ba; }
.hero-description { max-width:29rem; line-height:1.9; font-size:1.04rem; color:#575261; }
.hero-actions { display:flex; flex-wrap:wrap; align-items:center; gap:1rem; margin-top:2rem; }
.start-link,.preview-link,.preview-next { display:inline-flex; align-items:center; justify-content:center; gap:1rem; min-height:46px; font-weight:650; text-decoration:none; }
.start-link,.preview-link { border-radius:999px; padding:.7rem 1.35rem; }
.start-link { color:white; background:#493273; box-shadow:0 6px 14px #51397820; }
.start-link:hover { background:#382354; }
.preview-link { border:1px solid #c7bccc; color:#423a4d; background:#fff9; }
.preview-stage { position:relative; isolation:isolate; scroll-margin-top:6rem; }
.preview-stage::before { content:''; position:absolute; background:#e1d5f2; border:1px solid #cabbdf; inset:1.2rem -.65rem -.55rem .8rem; border-radius:1.5rem; transform:rotate(3deg); z-index:-1; }
.preview-window { overflow:hidden; border:1px solid #d8cddd; border-radius:1.3rem; background:#fffdfa; box-shadow:0 24px 54px -24px #4d35524d; }
.window-bar { position:relative; display:flex; align-items:center; justify-content:center; height:2.55rem; background:#f5f0f7; border-bottom:1px solid #e5dfea; color:#665b71; font:600 .74rem/1.3 'DM Sans',system-ui,sans-serif; }
.window-dots { position:absolute; left:1rem; display:flex; gap:.3rem; }
.window-dots i { width:.48rem; height:.48rem; background:#d4c3e4; border-radius:50%; }
.window-dots i:first-child { background:#e8bca8; } .window-dots i:last-child { background:#a8cbbe; }
.slash { margin:0 .35rem; color:#ae9dbb; }
.preview-tabs { display:flex; gap:.22rem; padding:.25rem; margin:1.15rem 1.4rem 0; background:#f2eef4; border-radius:.78rem; }
.preview-tabs button { flex:1; color:#5e5667; background:none; border:0; cursor:pointer; padding:.58rem .2rem; font-size:.82rem; border-radius:.6rem; }
.preview-tabs button[aria-pressed=true] { background:#fff; color:#513485; box-shadow:0 2px 7px #44305119; font-weight:700; }
.preview-content { padding:1rem 1.55rem .3rem; }
.report-head { display:flex; align-items:center; justify-content:space-between; gap:.5rem; padding:.25rem 0 .85rem; }
.report-caption { font-size:.74rem; color:#766c7d; margin-bottom:.38rem; }
.report-head h2 { font:700 clamp(1.25rem,2.1vw,1.8rem)/1.3 var(--display); }
.gauge { flex:none; width:4.65rem; aspect-ratio:1; border-radius:50%; background:radial-gradient(closest-side,#fffdfa 84%,transparent 86%),conic-gradient(from -90deg,#8662c7 var(--progress),#ebe4f2 0); display:flex; flex-direction:column; align-items:center; justify-content:center; }
.gauge strong { font:650 1.2rem/1.15 Georgia,serif; } .gauge span {font-size:.58rem;color:#62566d;}
.evidence {list-style:none; margin:0; padding:0;}
.evidence li {display:flex; align-items:center; justify-content:space-between; gap:.5rem; padding:.62rem 0; border-top:1px solid #eae5ec;}
.evidence strong,.evidence small {display:block;} .evidence strong {font-size:.85rem;} .evidence small {color:#6c6370;font-size:.73rem;margin-top:.2rem;}
.sample-state {flex:none;border-radius:2rem;padding:.27rem .57rem;font-size:.69rem;font-weight:650;}
.mint {background:#e1f0e8;color:#366851;} .peach {background:#f9e8d9;color:#85532d;} .lilac {background:#ece4fc;color:#66458d;} .neutral {background:#efedef;color:#655e69;}
.preview-next { width:100%; min-height:42px; border:0; border-top:1px solid #e9e2ed; background:#f8f4fa; color:#64458b; cursor:pointer; font-size:.8rem; }
.preview-next:hover,.preview-link:hover {background:#f2eaf9;}
.journey { padding:2.4rem 0 4rem; border-top:1px solid #d9cfdc; scroll-margin-top:5rem; }
.journey h2 { font:650 clamp(1.5rem,2.4vw,2rem)/1.4 var(--display); }
.journey-steps { display:grid; grid-template-columns:repeat(3,1fr); gap:2.2rem; margin-top:1.7rem; }
.journey article {display:flex; align-items:flex-start; gap:.85rem;}
.journey h3 {font-size:1rem;margin:0 0 .4rem;}
.journey p {font-size:.88rem;line-height:1.75;color:#655c68;}
.step-icon { flex:none; width:2.6rem;height:2.6rem;display:grid;place-items:center;border-radius:.85rem; }
.paper {background:#efe4f8;color:#73529a;} .paper i {width:15px;height:19px;border:1.6px solid;border-radius:2px;background:repeating-linear-gradient(to bottom,transparent 0 4px,currentColor 4px 5px) center 4px/8px 11px no-repeat;}
.path {background:#dcece2;color:#48735c;} .path i {width:18px;height:13px;border-left:2px solid;border-bottom:2px solid;border-radius:0 0 0 6px;transform:rotate(-25deg);}
.target {background:#f6e3d6;color:#935f44;} .target i {width:18px;height:18px;border:1.5px solid;border-radius:50%;background:radial-gradient(circle,currentColor 0 2px,transparent 3px 5px,currentColor 5px 6px,transparent 7px);}
@media (prefers-reduced-motion:no-preference) {
  .hero-copy,.preview-stage { animation: settle .45s ease-out both; }
  .preview-stage { animation-delay:.08s; }
  .start-link,.preview-link { transition:transform .18s ease,background-color .18s ease; }
  .start-link:hover,.preview-link:hover { transform:translateY(-2px); }
  @keyframes settle { from {opacity:.35;transform:translateY(9px);} to {opacity:1;transform:translateY(0);} }
}
@media(max-width:800px){.hero {grid-template-columns:1fr;gap:2.5rem;}.hero-copy {max-width:34rem;}.preview-stage {width:min(100%,32rem);justify-self:center;}.journey-steps {grid-template-columns:1fr;gap:1.2rem;}}
@media(max-width:540px){.hero,.journey {width:calc(100% - 2.5rem);}.hero {padding:2.6rem 0;}.preview-content {padding:.8rem 1rem .3rem;}.preview-tabs {margin:.85rem 1rem 0;}}
</style>

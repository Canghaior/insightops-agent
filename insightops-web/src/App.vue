<script setup lang="ts">
import { ArrowRight, Bell, ChatDotRound, Clock, Collection, Document, Files, FolderOpened, Guide, House, Menu, Operation, Switch } from '@element-plus/icons-vue'
import { computed, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'

import { getNotificationUnreadCount } from '@/api/intelligence'
import { getUnreadCount } from '@/api/updates'
import { useAuthStore } from '@/stores/auth'

const route = useRoute()
const router = useRouter()
const auth = useAuthStore()
const canManageAccounts = computed(() => auth.account?.systemRole === 'SYSTEM_ADMIN' || auth.account?.role === 'OWNER')
const isSystemAdmin = computed(() => auth.account?.systemRole === 'SYSTEM_ADMIN')
const unreadUpdates = ref(0)
const unreadNotifications = ref(0)
const unread = computed(() => unreadUpdates.value + unreadNotifications.value)
const menuOpen = ref(false)

const navigation = [
  { path: '/', label: '工作台', icon: House },
  { path: '/source-projects', label: '源码项目', icon: FolderOpened },
  { path: '/chat', label: '研究问答', icon: ChatDotRound },
  { path: '/reports', label: '报告与验证', icon: Document },
  { path: '/runs', label: '运行记录', icon: Clock },
]
const groups = [
  { label: '项目工具', items: [
    { path: '/upgrade-assessment', label: '升级评估', icon: Switch },
    { path: '/business-systems', label: '业务系统', icon: FolderOpened },
    { path: '/repository-analysis', label: '整仓分析', icon: Files },
    { path: '/agent-workflows', label: '研究模板', icon: Operation },
  ] },
  { label: '资料与提醒', items: [
    { path: '/projects', label: '关注的技术', icon: Collection },
    { path: '/knowledge-files', label: '项目资料', icon: Files },
    { path: '/updates', label: '更新与提醒', icon: Bell },
    { path: '/intelligence', label: '影响分析' },
    { path: '/digests', label: '摘要与通知' },
    { path: '/watch-rules', label: '提醒规则' },
  ] },
]
const accountLinks = [
  { path: '/memory', label: '研究偏好与记忆' }, { path: '/approvals', label: '待确认操作' },
  { path: '/workspace', label: '工作区成员' }, { path: '/settings', label: '账号设置' },
  { path: '/privacy', label: '隐私与数据' },
]
const managementLinks = [
  { path: '/admin/users', label: '用户管理' }, { path: '/admin/projects', label: '项目管理' },
  { path: '/admin/agent-tools', label: 'Agent 工具' }, { path: '/admin/agent-cost', label: '成本治理' },
  { path: '/admin/agent-evaluations', label: 'Agent 评测' }, { path: '/admin/agent-workflows', label: '工作流模板' },
  { path: '/admin/knowledge', label: '知识库采集', systemAdmin: true },
  { path: '/admin/quality', label: '质量复核', systemAdmin: true },
  { path: '/admin/public-beta', label: '公开 Beta', systemAdmin: true },
]
const visibleManagementLinks = computed(() => managementLinks.filter(item => !item.systemAdmin || isSystemAdmin.value))
const isActive = (path: string) => route.path === path || (path !== '/' && route.path.startsWith(path + '/'))
const activeSection = computed(() => [...navigation, ...groups.flatMap(group => group.items), ...accountLinks,
  ...visibleManagementLinks.value].find(item => isActive(item.path)))

async function loadUnread() {
  if (!auth.account) return
  try { unreadUpdates.value = await getUnreadCount() } catch { unreadUpdates.value = 0 }
}
async function loadNotificationUnread() {
  if (!auth.account) return
  try { unreadNotifications.value = await getNotificationUnreadCount() } catch { unreadNotifications.value = 0 }
}
async function loadBadges() { await Promise.all([loadUnread(), loadNotificationUnread()]) }

onMounted(() => {
  void loadBadges()
  globalThis.addEventListener('insightops:updates-changed', loadBadges)
  globalThis.addEventListener('insightops:notifications-changed', loadBadges)
})
onBeforeUnmount(() => {
  globalThis.removeEventListener('insightops:updates-changed', loadBadges)
  globalThis.removeEventListener('insightops:notifications-changed', loadBadges)
})
watch(() => route.fullPath, () => {
  menuOpen.value = false
  void loadBadges()
})

async function signOut() {
  await auth.signOut()
  await router.push('/login')
}
async function changeWorkspace(event: { target: unknown }) {
  const workspaceId = (event.target as { value: string }).value
  if (!workspaceId || workspaceId === auth.account?.workspaceId) return
  await auth.switchWorkspace(workspaceId)
  await router.replace('/')
  void loadBadges()
}
</script>

<template>
  <RouterView v-if="route.meta.public" />
  <div v-else class="app-shell">
    <a href="#main-content" class="skip-link">跳转到主要内容</a>
    <aside class="sidebar">
      <div class="sidebar-header">
        <RouterLink class="brand" to="/" aria-label="InsightOps 工作台">
          <span class="brand-mark" aria-hidden="true">IO</span>
          <strong>InsightOps</strong>
        </RouterLink>
        <button
          type="button" class="mobile-menu" :aria-expanded="menuOpen" aria-controls="sidebar-navigation"
          @click="menuOpen = !menuOpen"
        >
          <el-icon aria-hidden="true"><Menu /></el-icon>菜单
        </button>
      </div>
      <div id="sidebar-navigation" class="sidebar-panel" :class="{ 'menu-open': menuOpen }">
        <nav class="navigation" aria-label="主导航">
          <RouterLink
            v-for="item in navigation" :key="item.path" :to="item.path" :aria-label="item.label"
            :class="{ 'section-active': isActive(item.path) }" @click="menuOpen = false"
          >
            <el-icon aria-hidden="true"><component :is="item.icon" /></el-icon>
            <span>{{ item.label }}</span>
          </RouterLink>
        </nav>
        <details
          v-for="group in groups" :key="group.label" class="navigation-group"
          :open="group.items.some(item => isActive(item.path))"
        >
          <summary>
            {{ group.label }}
            <b v-if="group.label === '资料与提醒' && unread" class="nav-badge" aria-label="有未读更新或通知">{{ unread > 99 ? '99+' : unread }}</b>
          </summary>
          <nav class="navigation sub-navigation" :aria-label="group.label">
            <RouterLink
              v-for="item in group.items" :key="item.path" :to="item.path"
              :class="{ 'section-active': isActive(item.path) }" @click="menuOpen = false"
            >
              <el-icon v-if="item.icon" aria-hidden="true"><component :is="item.icon" /></el-icon>
              <span>{{ item.label }}</span>
              <b v-if="item.path === '/digests' && unreadNotifications" class="nav-badge">{{ unreadNotifications > 99 ? '99+' : unreadNotifications }}</b>
            </RouterLink>
          </nav>
        </details>
        <div class="sidebar-account">
          <details v-if="canManageAccounts" class="navigation-group" :open="route.path.startsWith('/admin/')">
            <summary>管理与诊断</summary>
            <nav class="navigation sub-navigation" aria-label="管理导航">
              <RouterLink v-for="item in visibleManagementLinks" :key="item.path" :to="item.path" @click="menuOpen = false">
                {{ item.label }}
              </RouterLink>
            </nav>
          </details>
          <details class="navigation-group account-group" :open="accountLinks.some(item => isActive(item.path))">
            <summary>个人与工作区</summary>
            <nav class="navigation sub-navigation" aria-label="个人与工作区">
              <RouterLink v-for="item in accountLinks" :key="item.path" :to="item.path" @click="menuOpen = false">{{ item.label }}</RouterLink>
            </nav>
            <div class="account-card">
              <strong>{{ auth.account?.displayName }}</strong>
              <p>{{ auth.account?.workspaceName }}</p>
              <label v-if="auth.workspaces.length > 1" class="workspace-switcher">切换工作区
                <select :value="auth.account?.workspaceId" @change="changeWorkspace">
                  <option v-for="workspace in auth.workspaces" :key="workspace.id" :value="workspace.id">{{ workspace.name }} · {{ workspace.role }}</option>
                </select>
              </label>
              <button type="button" class="text-button" @click="signOut">退出登录</button>
            </div>
          </details>
        </div>
      </div>
    </aside>

    <main id="main-content" class="content" tabindex="-1">
      <header class="topbar">
        <div class="topbar-context">
          <h1>业务系统升级与改造工作台</h1>
          <template v-if="activeSection?.path !== '/' && activeSection">
            <el-icon class="context-arrow" aria-hidden="true"><ArrowRight /></el-icon>
            <span>{{ activeSection.label }}</span>
          </template>
        </div>
        <RouterLink class="help-link" to="/getting-started"><el-icon aria-hidden="true"><Guide /></el-icon>使用指南</RouterLink>
      </header>
      <div class="route-content">
        <RouterView :key="route.name === 'upgrade-assessment' ? JSON.stringify([route.query.systemId, route.query.runId, route.query.baselineId]) : route.name === 'system-decision' ? JSON.stringify([route.params.id, route.query.runId]) : undefined" />
      </div>
    </main>
  </div>
</template>

<style scoped>
.app-shell { grid-template-columns: 226px minmax(0, 1fr); }
.sidebar {
  position: sticky; top: 0; height: 100dvh; min-width: 0; padding: 0;
  background: var(--panel); border-color: var(--line);
}
.sidebar-header { padding: 18px; border-bottom: 1px solid var(--line); }
.sidebar .brand { padding: 0; gap: 10px; font-size: 17px; letter-spacing: -.025em; }
.sidebar .brand-mark { width: 36px; height: 36px; border-radius: 10px; font-size: 14px; letter-spacing: 0; }
.sidebar-panel { flex: 1; display: flex; flex-direction: column; min-height: 0; padding: 14px 12px; overflow: auto; }
.sidebar .navigation { display: grid; margin: 0; gap: 3px; }
.sidebar .navigation a { justify-content: flex-start; min-height: 40px; padding: 8px 10px; gap: 10px; font-size: 14px; font-weight: 550; }
.sidebar .navigation span { display: inline; }
.sidebar .navigation a.section-active { color: var(--accent-strong); background: var(--accent-soft); font-weight: 700; box-shadow: none; }
.sidebar .navigation a.router-link-active { box-shadow: none; }
.sidebar .navigation .el-icon { flex: 0 0 17px; font-size: 17px; }
.navigation-group { margin-top: 11px; }
.navigation-group summary {
  display: flex; align-items: center; gap: 7px; padding: 8px 10px; border-radius: 8px;
  color: var(--muted); font-weight: 650; font-size: 13px; cursor: pointer; list-style: none;
}
.navigation-group summary::-webkit-details-marker { display: none; }
.navigation-group summary::before {
  content: ''; width: 6px; height: 6px; margin-right: 3px; border-right: 1.5px solid currentColor;
  border-bottom: 1.5px solid currentColor; transform: rotate(-45deg);
}
.navigation-group[open] summary::before { transform: rotate(45deg); }
.navigation-group summary:hover { background: var(--surface); color: var(--text); }
.sidebar .sub-navigation { margin: 3px 0 0 12px; padding-left: 5px; border-left: 1px solid var(--line); }
.sidebar .sub-navigation a { min-height: 35px; font-size: 13px; font-weight: 500; }
.nav-badge { min-width: 20px; color: var(--accent-strong); background: var(--accent-soft); font-size: 11px; }
.sidebar-account { margin-top: auto; padding-top: 14px; }
.account-group { border-top: 1px solid var(--line); padding-top: 8px; }
.account-card { margin: 8px 4px 0; padding: 10px; border: 1px solid var(--line); border-radius: 10px; background: var(--surface); }
.account-card p { margin: 4px 0; color: var(--muted); font-size: 12px; }
.account-card .text-button { margin-top: 8px; }
.content { min-width: 0; padding: 0 clamp(20px, 4vw, 56px) 48px; }
.content:focus { outline: none; }
.topbar { min-height: 68px; align-items: center; gap: 12px; padding: 10px 0; margin: 0 0 28px; }
.topbar-context { display: flex; align-items: center; flex-wrap: wrap; gap: 6px 9px; color: var(--muted); font-size: 13px; }
.topbar h1 { margin: 0; font-size: 14px; letter-spacing: 0; color: var(--text); }
.help-link { display: inline-flex; align-items: center; flex: 0 0 auto; gap: 6px; padding: 8px 10px; border-radius: 8px; font-size: 13px; color: var(--accent); }
.help-link:hover { background: var(--accent-soft); }
.route-content { max-width: 1480px; margin: 0 auto; min-width: 0; }
.mobile-menu { display: none; }
.skip-link { position: fixed; z-index: 10; left: 12px; top: 8px; transform: translateY(-160%); padding: 8px 12px; background: var(--panel); border-radius: 6px; }
.skip-link:focus { transform: none; }
@media (min-width: 761px) and (max-width: 1050px) {
  .app-shell { grid-template-columns: 188px minmax(0, 1fr); }
}
@media (max-width: 760px) {
  .app-shell { display: block; }
  .sidebar { position: static; display: block; height: auto; border-right: 0; border-bottom: 1px solid var(--line); }
  .sidebar-header { display: flex; align-items: center; justify-content: space-between; padding: 11px 16px; border-bottom: 0; }
  .mobile-menu { display: inline-flex; align-items: center; gap: 7px; min-height: 40px; padding: 7px 12px; border: 1px solid var(--line); border-radius: 8px; background: var(--panel); color: var(--text); cursor: pointer; }
  .sidebar-panel { display: none; max-height: 70dvh; border-top: 1px solid var(--line); }
  .sidebar-panel.menu-open { display: flex; }
  .content { padding: 0 16px 36px; }
  .topbar { min-height: 50px; margin-bottom: 18px; }
  .topbar-context { gap: 4px; }
  .topbar h1, .help-link { font-size: 12px; }
  .topbar-context span, .context-arrow { display: none; }
}
</style>

<script setup lang="ts">
import { ArrowRight, FolderOpened } from '@element-plus/icons-vue'
import { computed, onMounted, ref } from 'vue'
import { useRouter } from 'vue-router'

import {
  createSourceProject, listSavedRepositoryImports, listSourceProjects, sourceProjectError,
  type SavedRepositoryImport, type SourceProject,
} from '@/api/repositoryProjects'

const router = useRouter()
const projects = ref<SourceProject[]>([])
const sources = ref<SavedRepositoryImport[]>([])
const sourceId = ref('')
const selectedSource = computed(() => sources.value.find(source => source.id === sourceId.value))
const name = ref('')
const loading = ref(true)
const creating = ref(false)
const error = ref('')

async function load() {
  try {
    const [projectList, importList] = await Promise.all([listSourceProjects(), listSavedRepositoryImports()])
    projects.value = projectList
    sources.value = importList
  } catch (reason) {
    error.value = sourceProjectError(reason, '无法读取源码项目和已有导入。')
  } finally {
    loading.value = false
  }
}

async function create() {
  if (!selectedSource.value || creating.value) return
  creating.value = true
  error.value = ''
  try {
    const project = await createSourceProject(selectedSource.value.id, name.value.trim())
    await router.push({ name: 'source-project', params: { id: project.id } })
  } catch (reason) {
    error.value = sourceProjectError(reason, '无法保存源码项目，请重试。')
  } finally {
    creating.value = false
  }
}

onMounted(load)
</script>

<template>
  <section>
    <div class="section-heading">
      <div>
        <h2>源码项目</h2>
        <p>打开项目，使用已保存的源码发起任务并查看历史。</p>
      </div>
      <RouterLink class="secondary-button" to="/repository-analysis">导入源码</RouterLink>
    </div>
    <p v-if="error" role="alert" class="project-error">{{ error }}</p>
    <p v-if="loading" role="status">正在读取项目…</p>
    <ul v-else-if="projects.length" class="project-list">
      <li v-for="project in projects" :key="project.id" class="panel">
        <RouterLink :to="{ name: 'source-project', params: { id: project.id } }" :aria-label="project.name" class="project-link">
          <span class="project-icon"><el-icon aria-hidden="true"><FolderOpened /></el-icon></span>
          <div class="project-copy">
            <strong>{{ project.name }}</strong>
            <p>{{ project.rootName === project.name ? '' : project.rootName + ' · ' }}源码 v{{ project.version }} · {{ project.fileCount.toLocaleString() }} 个文本文件</p>
          </div>
          <el-icon class="project-arrow" aria-hidden="true"><ArrowRight /></el-icon>
        </RouterLink>
      </li>
    </ul>
    <p v-else>暂无源码项目。</p>
    <form v-if="sources.length" class="panel project-create" @submit.prevent="create">
      <h3>从已有导入创建项目</h3>
      <label>源码导入
        <select v-model="sourceId" :disabled="creating" required>
          <option value="" disabled>选择一份已导入的源码</option>
          <option v-for="source in sources" :key="source.id" :value="source.id">
            {{ source.rootName }} · {{ source.fileCount.toLocaleString() }} 个文件 · {{ new Date(source.importedAt).toLocaleString('zh-CN') }} · {{ source.runId.slice(0, 8) }}
          </option>
        </select>
      </label>
      <label>项目名称
        <input v-model="name" maxlength="160" :placeholder="selectedSource?.rootName || '默认使用项目目录名'" :disabled="creating">
      </label>
      <div><button class="primary-button" type="submit" :disabled="creating || !sourceId">{{ creating ? '正在创建…' : '创建项目' }}</button></div>
    </form>
  </section>
</template>

<style scoped>
.project-list { display: grid; grid-template-columns: repeat(auto-fit, minmax(min(260px, 100%), 1fr)); list-style: none; gap: 12px; padding: 0; }
.project-list .panel { padding: 0; min-width: 0; }
.project-link { display: flex; align-items: center; gap: 12px; min-width: 0; padding: 17px; border-radius: inherit; }
.project-link:hover { background: var(--surface); color: var(--accent); }
.project-icon { display: grid; place-items: center; flex: 0 0 35px; height: 35px; color: var(--accent); background: var(--accent-soft); border-radius: 9px; }
.project-copy { min-width: 0; overflow-wrap: anywhere; }
.project-copy p { margin: 5px 0 0; color: var(--muted); font-size: 13px; }
.project-arrow { margin-left: auto; flex-shrink: 0; color: var(--muted); }
.project-create { padding: 20px; }
.project-create { max-width: 690px; display: grid; gap: 14px; margin-top: 18px; }
.project-create h3 { margin: 0; }
.project-create label { display: grid; gap: 6px; }
.project-create input, .project-create select { min-width: 0; padding: 10px; border-radius: 8px; border: 1px solid var(--line); background: var(--panel-soft); color: inherit; }
.project-error { color: var(--danger); }
</style>

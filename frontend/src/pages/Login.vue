<template>
  <div class="login-page">
    <div class="login-shell">
      <div class="login-card">
        <div class="brand">
          <div class="brand-icon">🎓</div>
          <h1>辅导员AI问答助手</h1>
          <p>登录后继续使用</p>
        </div>

        <div class="tabs" role="tablist">
          <button
            class="tab"
            :class="{ active: roleTab === 'STUDENT' }"
            type="button"
            role="tab"
            @click="switchTab('STUDENT')"
          >学生登录</button>
          <button
            class="tab"
            :class="{ active: roleTab === 'ADMIN' }"
            type="button"
            role="tab"
            @click="switchTab('ADMIN')"
          >管理员登录</button>
        </div>

        <form class="form" @submit.prevent="submit">
          <label class="field">
            <span class="field-label">用户名</span>
            <input
              v-model.trim="username"
              type="text"
              name="username"
              autocomplete="username"
              placeholder="请输入用户名"
              :disabled="loading"
            />
          </label>
          <label class="field">
            <span class="field-label">密码</span>
            <input
              v-model="password"
              type="password"
              name="password"
              autocomplete="current-password"
              placeholder="请输入密码"
              :disabled="loading"
            />
          </label>

          <p v-if="errorMsg" class="error">{{ errorMsg }}</p>

          <button class="submit" type="submit" :disabled="loading || !username || !password">
            {{ loading ? '登录中...' : (roleTab === 'ADMIN' ? '管理员登录' : '学生登录') }}
          </button>
        </form>
      </div>

      <aside class="demo-card" aria-label="演示账号">
        <div class="demo-header">
          <span class="demo-badge">在线演示</span>
          <h2>体验账号</h2>
          <p>点击「一键填入」即可快速体验对应角色功能</p>
        </div>

        <div class="demo-list">
          <div
            v-for="item in demoAccounts"
            :key="item.username"
            class="demo-item"
          >
            <div class="demo-item-head">
              <div>
                <div class="demo-role">{{ item.label }}</div>
                <div class="demo-desc">{{ item.desc }}</div>
              </div>
              <button
                type="button"
                class="demo-fill-btn"
                :disabled="loading"
                @click="fillDemo(item)"
              >一键填入</button>
            </div>
            <div class="demo-creds">
              <span>账号：<code>{{ item.username }}</code></span>
              <span>密码：<code>{{ item.password }}</code></span>
            </div>
          </div>
        </div>

        <div class="demo-tip">
          <strong>推荐体验：</strong>多轮追问「本科生因病休学应该怎么办？」→「那到期怎么回来？」验证 Query 改写、引用溯源与 SSE 流式输出。
        </div>
      </aside>
    </div>
  </div>
</template>

<script setup>
import { ref } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import auth from '../stores/auth.js'

const route = useRoute()
const router = useRouter()

const roleTab = ref('STUDENT')
const username = ref('')
const password = ref('')
const loading = ref(false)
const errorMsg = ref('')

const demoAccounts = [
  {
    roleTab: 'STUDENT',
    label: '学生体验账号',
    desc: '多轮流式 RAG 问答、原文溯源、危机预警',
    username: 'student1',
    password: 'Demo@2026'
  },
  {
    roleTab: 'ADMIN',
    label: '管理员演示账号',
    desc: '知识库维护、系统提示词、问答监控与告警',
    username: 'demo_admin',
    password: 'Demo@2026'
  }
]

function switchTab(tab) {
  if (loading.value) return
  roleTab.value = tab
  errorMsg.value = ''
}

function fillDemo(item) {
  if (loading.value) return
  roleTab.value = item.roleTab
  username.value = item.username
  password.value = item.password
  errorMsg.value = ''
}

async function submit() {
  if (loading.value || !username.value || !password.value) return
  loading.value = true
  errorMsg.value = ''
  try {
    const user = await auth.login(username.value, password.value)
    const role = user?.role || ''
    if (roleTab.value === 'ADMIN' && role !== 'ADMIN') {
      auth.logout()
      errorMsg.value = '该账号不是管理员，请切换到学生登录'
      return
    }
    if (roleTab.value === 'STUDENT' && role === 'ADMIN') {
      // 管理员账号在学生 tab 登录也允许，直接进后台
    }
    const redirect = typeof route.query.redirect === 'string' ? route.query.redirect : ''
    if (redirect && redirect.startsWith('/')) {
      router.replace(redirect)
    } else {
      router.replace(role === 'ADMIN' ? '/admin' : '/chat')
    }
  } catch (e) {
    errorMsg.value = e?.message || '登录失败，请检查用户名和密码'
  } finally {
    loading.value = false
  }
}
</script>

<style scoped>
.login-page {
  min-height: 100vh;
  display: flex;
  align-items: center;
  justify-content: center;
  padding: 24px;
  background: #f5f7fa;
}

.login-shell {
  display: flex;
  align-items: stretch;
  justify-content: center;
  gap: 20px;
  width: 100%;
  max-width: 760px;
}

.login-card {
  flex: 1 1 390px;
  width: 100%;
  max-width: 400px;
  background: #ffffff;
  border: 1px solid #e4e8ee;
  border-radius: 16px;
  padding: 36px 32px 28px;
  box-shadow: 0 12px 32px rgba(40, 56, 74, 0.07);
}

.demo-card {
  flex: 0 1 330px;
  display: flex;
  flex-direction: column;
  justify-content: space-between;
  gap: 16px;
  background: #ffffff;
  border: 1px solid #e4e8ee;
  border-radius: 16px;
  padding: 28px 24px;
  box-shadow: 0 12px 32px rgba(40, 56, 74, 0.07);
}

.demo-header {
  display: flex;
  flex-direction: column;
  gap: 6px;
}

.demo-badge {
  align-self: flex-start;
  padding: 3px 10px;
  border-radius: 999px;
  background: #eaf1ff;
  color: #1f64da;
  font-size: 12px;
  font-weight: 700;
}

.demo-header h2 {
  margin: 2px 0 0;
  color: #2d3741;
  font-size: 18px;
  font-weight: 700;
}

.demo-header p {
  margin: 0;
  color: #7c8997;
  font-size: 13px;
  line-height: 1.5;
}

.demo-list {
  display: flex;
  flex-direction: column;
  gap: 12px;
}

.demo-item {
  padding: 13px 14px;
  border: 1px solid #e6ebf2;
  border-radius: 12px;
  background: #f8fafd;
  display: flex;
  flex-direction: column;
  gap: 10px;
}

.demo-item-head {
  display: flex;
  align-items: flex-start;
  justify-content: space-between;
  gap: 10px;
}

.demo-role {
  color: #22303e;
  font-size: 14px;
  font-weight: 700;
}

.demo-desc {
  margin-top: 3px;
  color: #6b7785;
  font-size: 12px;
  line-height: 1.45;
}

.demo-fill-btn {
  flex-shrink: 0;
  padding: 6px 11px;
  border: 1px solid #c9dbff;
  border-radius: 8px;
  background: #ffffff;
  color: #1f64da;
  font-size: 12px;
  font-weight: 600;
  cursor: pointer;
  transition: all 0.16s;
}

.demo-fill-btn:hover:not(:disabled) {
  background: #2f6df0;
  border-color: #2f6df0;
  color: #ffffff;
}

.demo-fill-btn:disabled {
  opacity: 0.5;
  cursor: not-allowed;
}

.demo-creds {
  display: flex;
  flex-wrap: wrap;
  gap: 8px 14px;
  padding-top: 8px;
  border-top: 1px dashed #dde4ee;
  color: #556372;
  font-size: 12px;
}

.demo-creds code {
  padding: 2px 6px;
  border-radius: 5px;
  background: #eef3fa;
  color: #1a2733;
  font-family: ui-monospace, SFMono-Regular, Menlo, monospace;
  font-size: 12px;
  user-select: all;
}

.demo-tip {
  padding: 11px 13px;
  border-radius: 10px;
  background: #f2f6ff;
  border: 1px solid #dce7ff;
  color: #41556c;
  font-size: 12px;
  line-height: 1.55;
}

.demo-tip strong {
  color: #1f64da;
}

.brand { text-align: center; margin-bottom: 26px; }
.brand-icon {
  display: grid; place-items: center;
  width: 56px; height: 56px;
  margin: 0 auto 14px;
  border-radius: 14px;
  font-size: 26px;
  background: #eef2f7;
  color: #2f6df0;
}
.brand h1 { margin: 0; color: #2d3741; font-size: 20px; letter-spacing: -0.01em; }
.brand p { margin: 6px 0 0; color: #8a96a3; font-size: 13px; }

.tabs {
  display: grid; grid-template-columns: 1fr 1fr; gap: 6px;
  background: #f0f2f5;
  border: 1px solid #e4e8ee;
  border-radius: 10px;
  padding: 4px;
  margin-bottom: 20px;
}
.tab {
  padding: 9px 0;
  border: 0; border-radius: 8px;
  background: transparent;
  color: #6b7785;
  font-size: 14px; font-weight: 600;
  transition: all 0.18s;
}
.tab:hover { color: #2d3741; }
.tab.active {
  color: #1f64da;
  background: #ffffff;
  box-shadow: 0 1px 3px rgba(40, 56, 74, 0.1);
}

.form { display: flex; flex-direction: column; gap: 14px; }
.field { display: flex; flex-direction: column; gap: 6px; }
.field-label { color: #6b7785; font-size: 12px; font-weight: 600; }
.field input {
  padding: 11px 13px;
  border: 1px solid #d8dee6;
  border-radius: 9px;
  background: #fbfcfd;
  color: #2d3741;
  font-size: 14px;
  outline: none;
  transition: border-color 0.18s, box-shadow 0.18s;
}
.field input::placeholder { color: #a8b2bd; }
.field input:focus {
  border-color: #2f6df0;
  box-shadow: 0 0 0 3px rgba(47, 109, 240, 0.12);
}
.field input:disabled { opacity: 0.6; background: #f3f5f8; }

.error {
  margin: 0;
  padding: 9px 12px;
  border-radius: 9px;
  background: #fdeced;
  border: 1px solid #f4c4c8;
  color: #c0392b;
  font-size: 13px;
}

.submit {
  margin-top: 4px;
  padding: 12px;
  border: 0; border-radius: 10px;
  background: #2f6df0;
  color: #fff; font-size: 15px; font-weight: 700;
  transition: background 0.18s, transform 0.18s;
}
.submit:hover:not(:disabled) { background: #2360db; transform: translateY(-1px); }
.submit:disabled { background: #b7c4d6; color: #f2f5f9; cursor: not-allowed; }



@media (max-width: 760px) {
  .login-shell {
    flex-direction: column;
    align-items: center;
    max-width: 400px;
  }
  .demo-card {
    flex: none;
    width: 100%;
  }
}

@media (max-width: 480px) {
  .login-card { padding: 28px 20px 22px; }
  .demo-card { padding: 22px 18px; }
}
</style>

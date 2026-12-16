<script setup lang="ts">
import { reactive } from 'vue';
import { useAuthStore } from '@/store/modules/auth';

const auth = useAuthStore();
const model = reactive({ username: '', password: '' });

async function submit() {
  if (auth.loginLoading || !model.username.trim() || !model.password) return;
  if (!(await auth.login(model.username.trim(), model.password))) model.password = '';
}
</script>

<template>
  <NForm :model="model" size="large" @submit.prevent="submit">
    <NFormItem label="账号" label-for="workshop-username">
      <NInput v-model:value="model.username" placeholder="请输入账号" :input-props="{ id: 'workshop-username', autocomplete: 'username', required: true }" />
    </NFormItem>
    <NFormItem label="密码" label-for="workshop-password">
      <NInput v-model:value="model.password" type="password" show-password-on="click" placeholder="请输入密码"
        :input-props="{ id: 'workshop-password', autocomplete: 'current-password', required: true }" />
    </NFormItem>
    <NAlert v-if="auth.loginError" type="error" class="mb-16px" role="alert">{{ auth.loginError }}</NAlert>
    <NButton type="primary" size="large" block attr-type="submit" :loading="auth.loginLoading">登录</NButton>
  </NForm>
</template>

<script setup lang="ts">
import { computed } from 'vue'
import Message from 'primevue/message'

const props = defineProps<{
  error: unknown
}>()

const message = computed<string>(() => {
  const error = props.error
  if (error && typeof error === 'object') {
    const candidate = error as {
      response?: { data?: { exception?: unknown } }
      message?: unknown
    }
    if (typeof candidate.response?.data?.exception === 'string') {
      return candidate.response.data.exception
    }
    if (typeof candidate.message === 'string') {
      return candidate.message
    }
  }
  return error == null ? '' : String(error)
})
</script>
<template>
  <Message severity="error">
    <div>{{ message }}</div>
  </Message>
</template>

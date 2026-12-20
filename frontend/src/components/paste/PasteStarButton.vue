<script setup lang="ts">
import Button from 'primevue/button'
import { ref, watch } from 'vue'
import { useAsyncState } from '@vueuse/core'
import { client } from '@/main.ts'
import type { Paste } from '@/types/paste.ts'
import { useCurrentUserStore } from '@/stores/current-user.ts'

const props = defineProps<{
  paste: Paste
  pasteId: string
  rounded?: boolean
  text?: boolean
  severity?: string
  size?: 'small' | 'large'
}>()

const currentUser = useCurrentUserStore()

// Local copy of the starred state: mutating the prop object directly worked
// only because every parent happened to share the same reactive object.
const starred = ref(props.paste?.starred ?? false)
watch(
  () => props.paste?.starred,
  (value) => {
    starred.value = value ?? false
  },
)

const { isLoading: starLoading, execute: toggleStar } = useAsyncState(
  async () => {
    if (starred.value) {
      await client.delete(`/api/v2/paste/${props.pasteId}/star`)
      starred.value = false
    } else {
      await client.post(`/api/v2/paste/${props.pasteId}/star`)
      starred.value = true
    }
  },
  undefined,
  { immediate: false },
)
</script>

<template>
  <Button
    v-if="currentUser.user?.logged_in"
    @click="() => toggleStar()"
    :severity="severity || 'contrast'"
    rounded
    text
    :icon="`ti ti-star text-xl ${starred ? 'text-yellow-500' : ''}`"
    v-tooltip="{ value: 'Star', showDelay: 500 }"
    :loading="starLoading"
    :aria-label="$t('components.pasteStarButton.star')"
  />
</template>

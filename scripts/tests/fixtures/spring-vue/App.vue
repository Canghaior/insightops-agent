<script setup>
import { ref, onMounted } from 'vue'
const count = ref(null)
const state = ref('Loading')
const units = ref(2)
const load = async () => {
  count.value = await (await fetch('/api/count')).json()
}
onMounted(async () => {
  await load()
  state.value = 'Ready'
})
async function submit() {
  state.value = 'Pending'
  const result = await fetch('/api/orders?units=' + units.value, { method: 'POST' })
  await load()
  state.value = result.status === 201 ? 'Saved' : 'Rejected'
}
</script>

<template>
  <main>
    <h1>Orders</h1>
    <label>Units <input id="units" type="number" v-model="units"></label>
    <button id="save" @click="submit">Submit</button>
    <p id="state">{{ state }}</p>
    Saved orders <strong id="count">{{ count }}</strong>
  </main>
</template>

<style>
body { font: 18px system-ui; background: #eff3ff; color: #1e385f; }
main { max-width: 400px; margin: 6vh auto; padding: 24px; background: white; border-radius: 16px; }
input, button { font: inherit; padding: 8px; margin: 4px; border-radius: 6px; }
input { width: 70px; }
button { color: white; background: #1f50ac; border: 0; }
</style>

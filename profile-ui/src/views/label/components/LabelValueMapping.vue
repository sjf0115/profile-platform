<template>
  <div class="label-value-mapping">
    <el-divider>标签值映射</el-divider>

    <el-form-item label="值映射来源">
      <el-radio-group v-model="local.code_source">
        <el-radio :label="0">无（直接展示原始码）</el-radio>
        <el-radio v-if="allowInline" :label="1">标签内联映射</el-radio>
        <el-radio :label="2">共享码表</el-radio>
      </el-radio-group>
    </el-form-item>

    <!-- (a) 内联：子表编辑器 -->
    <el-form-item v-if="allowInline && local.code_source === 1" label="内联映射">
      <div class="value-mapping-editor">
        <div v-for="(row, idx) in local.value_mapping" :key="idx" class="mapping-row">
          <el-input v-model="row.code" placeholder="值码，如 10001" style="width: 160px" />
          <el-input v-model="row.name" placeholder="业务名，如 华为应用市场" style="width: 200px" />
          <el-button link type="danger" @click="removeRow(idx)">删除</el-button>
        </div>
        <el-button link type="primary" @click="addRow">+ 添加一行</el-button>
      </div>
    </el-form-item>

    <!-- (c) 共享：码空间下拉（可即时新建） -->
    <el-form-item v-if="local.code_source === 2" label="共享码表">
      <div class="dict-type-select">
        <el-select
          v-model="local.dict_type"
          placeholder="选择码空间"
          style="width: 220px"
          filterable
          allow-create
          default-first-option
          @change="handleDictTypeChange"
        >
          <el-option
            v-for="t in dictTypes"
            :key="t.dict_type"
            :label="`${t.type_name}（${t.dict_type}）`"
            :value="t.dict_type"
          />
        </el-select>
        <el-button link type="primary" @click="newDictDialogVisible = true">新建码空间</el-button>
      </div>
      <div v-if="currentDictValues.length" class="dict-preview">
        <el-tag
          v-for="v in currentDictValues.slice(0, 20)"
          :key="v.code"
          size="small"
          class="dict-tag"
        >{{ v.code }} → {{ v.name }}</el-tag>
      </div>
    </el-form-item>

    <!-- 新建码空间 -->
    <el-dialog v-model="newDictDialogVisible" title="新建码空间" width="420px">
      <el-form :model="newDictForm" label-width="90px">
        <el-form-item label="类型码">
          <el-input v-model="newDictForm.dict_type" placeholder="稳定英文/拼音码，如 app_channel" />
        </el-form-item>
        <el-form-item label="中文名">
          <el-input v-model="newDictForm.type_name" placeholder="如 安装渠道" />
        </el-form-item>
        <el-form-item label="备注">
          <el-input v-model="newDictForm.remark" type="textarea" :rows="2" placeholder="可选" />
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="newDictDialogVisible = false">取消</el-button>
        <el-button type="primary" @click="handleCreateDictType">确定</el-button>
      </template>
    </el-dialog>
  </div>
</template>

<script setup lang="ts">
import { reactive, ref, onMounted } from 'vue'
import { ElMessage } from 'element-plus'
import { dictApi, type DictType, type LabelValueCode } from '@/api/dict'

// 值映射模型：与后端 LabelRequest(code_source/dict_type) + LabelConfig.value_mapping 对齐
export interface ValueMappingItem {
  code: string
  name: string
  sort?: number
}
export interface ValueMappingModel {
  code_source: number
  dict_type?: string
  value_mapping?: ValueMappingItem[]
}

const props = withDefaults(defineProps<{
  // 是否允许「标签内联映射」。自定义标签(create-custom)的 config 存表达式字符串，
  // 无处安放 value_mapping，故传 false 仅开放「共享码表」。
  allowInline?: boolean
}>(), {
  allowInline: true
})

const local = reactive<ValueMappingModel & { dict_type: string; value_mapping: ValueMappingItem[] }>({
  code_source: 0,
  dict_type: '',
  value_mapping: []
})

const dictTypes = ref<DictType[]>([])
const currentDictValues = ref<LabelValueCode[]>([])
const newDictDialogVisible = ref(false)
const newDictForm = reactive<DictType>({ dict_type: '', type_name: '', remark: '' })

// 加载码空间列表
const fetchDictTypes = async () => {
  try {
    const res = await dictApi.listTypes()
    dictTypes.value = res.data.data || []
  } catch (error) {
    console.error('获取码空间列表失败:', error)
  }
}

// 内联映射行操作
const addRow = () => {
  local.value_mapping.push({ code: '', name: '', sort: local.value_mapping.length })
}
const removeRow = (idx: number) => {
  local.value_mapping.splice(idx, 1)
}

// 选择/切换码空间时预览其明细码值
const handleDictTypeChange = async (val: string) => {
  currentDictValues.value = []
  if (!val) return
  try {
    const res = await dictApi.listValues(val)
    currentDictValues.value = res.data.data || []
  } catch (error) {
    console.error('获取码值明细失败:', error)
  }
}

// 新建码空间
const handleCreateDictType = async () => {
  if (!newDictForm.dict_type || !newDictForm.type_name) {
    ElMessage.warning('请填写类型码与中文名')
    return
  }
  try {
    await dictApi.saveType({ ...newDictForm })
    ElMessage.success('码空间已创建')
    await fetchDictTypes()
    local.dict_type = newDictForm.dict_type
    await handleDictTypeChange(newDictForm.dict_type)
    newDictDialogVisible.value = false
    newDictForm.dict_type = ''
    newDictForm.type_name = ''
    newDictForm.remark = ''
  } catch (error) {
    console.error('创建码空间失败:', error)
  }
}

/** 供父组件提交时读取归一化后的映射模型 */
const getModel = (): ValueMappingModel => {
  if (local.code_source === 1) {
    return {
      code_source: 1,
      value_mapping: local.value_mapping
        .filter(r => r.code && r.name)
        .map((r, i) => ({ code: r.code, name: r.name, sort: i }))
    }
  }
  if (local.code_source === 2) {
    return { code_source: 2, dict_type: local.dict_type || undefined }
  }
  return { code_source: 0 }
}

/** 供父组件编辑模式回填 */
const setValue = (m?: ValueMappingModel | null) => {
  local.code_source = m?.code_source ?? 0
  local.dict_type = m?.dict_type ?? ''
  local.value_mapping = m?.value_mapping ? m.value_mapping.map(r => ({ ...r })) : []
  if (local.code_source === 2 && local.dict_type) {
    handleDictTypeChange(local.dict_type)
  }
}

defineExpose({ getModel, setValue })

onMounted(fetchDictTypes)
</script>

<style scoped lang="scss">
.label-value-mapping {
  .value-mapping-editor {
    display: flex;
    flex-direction: column;
    gap: 8px;
    width: 100%;

    .mapping-row {
      display: flex;
      align-items: center;
      gap: 8px;
    }
  }

  .dict-type-select {
    display: flex;
    align-items: center;
    gap: 12px;
  }

  .dict-preview {
    margin-top: 10px;
    display: flex;
    flex-wrap: wrap;
    gap: 6px;

    .dict-tag {
      max-width: 220px;
      overflow: hidden;
      text-overflow: ellipsis;
      white-space: nowrap;
    }
  }
}
</style>

import request from '@/utils/request'
import type { ApiResponse } from '@/types'

// 码空间（共享字典类型）
export interface DictType {
  id?: number
  dict_type: string
  type_name: string
  remark?: string
  is_valid?: number
}

// 码空间明细（code -> name）
export interface LabelValueCode {
  id?: number
  dict_type?: string
  code: string
  name: string
  sort?: number
  ext?: string
  is_valid?: number
}

// 标签解析后的候选值
export interface LabelValueOption {
  code: string
  name: string
  sort?: number
}

export const dictApi = {
  // 码空间列表（下拉）
  listTypes: () => {
    return request.get<ApiResponse<DictType[]>>('/dict/types')
  },

  // 保存码空间（新增/更新）
  saveType: (data: DictType) => {
    return request.post<ApiResponse<boolean>>('/dict/type', data)
  },

  // 某码空间的明细码值
  listValues: (dictType: string) => {
    return request.get<ApiResponse<LabelValueCode[]>>(`/dict/type/${dictType}/values`)
  },

  // 全量保存某码空间的明细码值
  saveValues: (dictType: string, values: LabelValueCode[]) => {
    return request.post<ApiResponse<boolean>>(`/dict/type/${dictType}/values`, values)
  },

  // 某标签解析后的候选值（圈选值下拉用）
  labelOptions: (labelId: string) => {
    return request.get<ApiResponse<LabelValueOption[]>>(`/dict/label/${labelId}/options`)
  },
}

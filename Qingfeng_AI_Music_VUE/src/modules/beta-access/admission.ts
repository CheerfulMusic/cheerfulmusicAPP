import type { InjectionKey, Ref } from 'vue'

export const inviteAdmissionKey: InjectionKey<Readonly<Ref<boolean>>> = Symbol('inviteAdmission')

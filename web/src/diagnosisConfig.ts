import { localDiagnosisPort } from './localDiagnosis.mjs'

export const diagnosisPort = import.meta.env.DEV
  ? localDiagnosisPort(true, window.location.protocol, window.location.hostname, import.meta.env.VITE_FIELDWARD_DIAGNOSIS_PORT)
  : undefined

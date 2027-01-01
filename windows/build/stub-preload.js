// Preload stub for build/verify-login-flow.js: the real UI, but without the engine behind it.
'use strict';
const { contextBridge } = require('electron');

const canais = [
  'estado', 'enviarCodigo', 'entrar', 'senha', 'qrIniciar', 'qrCancelar', 'pararReconexao',
  'limparPrevias', 'montar', 'desmontar', 'instalarWinfsp', 'abrirUnidade', 'letras', 'backup',
  'conversas', 'listarSetup', 'concluirSetup', 'salvarSync', 'sincronizar', 'buscarMudancas', 'reativarPasta', 'esquecerPasta',
  'sair', 'abrirDados', 'opcoes', 'salvarOpcoes', 'escolherPastaCache', 'validarChaveApi',
  'salvarChaveApi', 'limparChaveApi', 'cifraLigar', 'cifraDesligar', 'cifraDesbloquear', 'cifraTrocar',
  'verificarAtualizacao', 'ignorarAtualizacao', 'abrirAtualizacao', 'baixarEInstalarAtualizacao',
];

let estadoAtual = { status: 'desconectado', hasApi: false, variante: 'public', user: null, qr: null, sync: { pastas: [] }, stats: { bytes: 0, files: 0, dirs: 0 }, freeLetters: ['T', 'U'], letter: 'T', miniaturas: null, previas: null, cifra: null, apiKey: null, winfsp: true, channel: null, activity: [], log: [] };
const api = {};
const respostas = {};
const chamadas = [];
for (const k of canais) api[k] = async (...a) => { chamadas.push({ canal: k, args: a }); return (respostas[k] ? respostas[k] : { ok: true, data: {} }); };
// contextBridge copies values across worlds, so the call log is handed over through functions
// (a shared array would read as a frozen snapshot inside the page).
api.__chamadas = () => chamadas.map((c) => ({ canal: c.canal, args: c.args.slice() }));
api.__limparChamadas = () => { chamadas.length = 0; };
api.estado = async () => { chamadas.push({ canal: 'estado', args: [] }); return { ok: true, data: estadoAtual }; };
api.__setEstado = (s) => { estadoAtual = s; };
api.__setResposta = (canal, r) => { respostas[canal] = r; };
api.aoMudarEstado = () => {};
api.aoErro = () => {};
api.aoBackupProgress = () => {};
api.aoAtualizacaoProgresso = () => {};

contextBridge.exposeInMainWorld('api', api);

import { createConnectServer } from './server.mjs';

function parseArgs(argv) {
  const args = { host: '127.0.0.1', port: 47821 };
  for (let i = 0; i < argv.length; i += 1) {
    const a = argv[i];
    if (a === '--port' && argv[i + 1]) {
      args.port = Number(argv[++i]) || 47821;
    } else if (a === '--host' && argv[i + 1]) {
      args.host = argv[++i];
    } else if (a === '--allow-lan') {
      throw new Error('Use bridge.mjs com HTTPS para controle entre aparelhos.');
    } else if (a === '--help' || a === '-h') {
      console.log([
        'Ouvira Connect Local + Player Web (0.8.0)',
        '',
        'Uso: node clients/connect/cli.mjs [--port 47821] [--host 127.0.0.1]',
        '',
        'Opções:',
        '  --port <número>   Porta local (padrão: 47821)',
        '  --host <endereço> Interface de escuta (padrão: 127.0.0.1, somente loopback)',
        '  Entre aparelhos, configure a ponte HTTPS conforme clients/README.md.',
      ].join('\n'));
      process.exit(0);
    }
  }
  return args;
}

const opts = parseArgs(process.argv.slice(2));
const instance = createConnectServer(opts);
const info = await instance.listen();

console.log('');
console.log('  Ouvira Connect Local (0.8.0) pronto');
console.log(`  • Player Web:       ${info.baseUrl}/`);
console.log(`  • Controle Remoto:  ${info.remoteUrl}`);
console.log(`  • Saúde da API:     ${info.baseUrl}/api/v1/health`);
console.log(`  • Escuta segura:    ${info.host} (somente máquina local)`);
console.log('');
console.log('  Dica para Android via USB (sem expor na rede):');
console.log(`    adb reverse tcp:${info.port} tcp:${info.port}`);
console.log(`    e abra a URL segura de pareamento no navegador do Android.`);
console.log('');

const shutdown = async () => {
  await instance.close();
  process.exit(0);
};
process.on('SIGINT', shutdown);
process.on('SIGTERM', shutdown);

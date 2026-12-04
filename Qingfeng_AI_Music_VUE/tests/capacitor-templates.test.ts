// @vitest-environment node
import { execFileSync } from 'node:child_process'
import { copyFileSync, existsSync, mkdirSync, mkdtempSync, readFileSync, rmSync, symlinkSync, writeFileSync } from 'node:fs'
import { tmpdir } from 'node:os'
import { join } from 'node:path'
import { fileURLToPath } from 'node:url'
import { expect, it } from 'vitest'

it('Capacitor extracts its Android template and syncs the web application', () => {
  const project = mkdtempSync(join(tmpdir(), 'capacitor project '))
  try {
    copyFileSync(new URL('../package.json', import.meta.url), join(project, 'package.json'))
    symlinkSync(fileURLToPath(new URL('../node_modules', import.meta.url)), join(project, 'node_modules'), 'junction')
    writeFileSync(join(project, 'capacitor.config.json'), JSON.stringify({
      appId: 'com.example.templatecheck', appName: 'Template check', webDir: 'dist',
    }))
    mkdirSync(join(project, 'dist'))
    const html = '<html><head></head><body>Template check</body></html>'
    writeFileSync(join(project, 'dist', 'index.html'), html)

    const cli = join(project, 'node_modules', '@capacitor', 'cli', 'bin', 'capacitor')
    execFileSync(process.execPath, [cli, 'add', 'android'], {
      cwd: project, env: { ...process.env, CI: '1' }, timeout: 15_000,
    })

    expect(existsSync(join(project, 'android', 'gradlew.bat'))).toBe(true)
    const assets = join(project, 'android', 'app', 'src', 'main', 'assets', 'public')
    expect(readFileSync(join(assets, 'index.html'), 'utf8')).toBe(html)
  } finally {
    rmSync(project, { recursive: true, force: true })
  }
}, 20_000)

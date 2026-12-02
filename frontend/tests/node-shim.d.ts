/* 只为样式守门测试服务的极简类型声明。
   项目没有安装 @types/node，而样式测试需要在 Node 侧读文件；
   这里只声明用到的几个符号，避免为一个测试引入整套 Node 类型。 */

declare module 'node:fs' {
  const fs: {
    readFileSync(path: string, encoding: 'utf8'): string
    readdirSync(path: string, options: { recursive: true }): string[]
  }
  export default fs
}

declare module 'node:path' {
  const path: {
    resolve(...segments: string[]): string
    join(...segments: string[]): string
  }
  export default path
}

declare const __dirname: string

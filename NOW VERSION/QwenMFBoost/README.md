## 快速上手

### 1. 开发

```
npm install
npm run start
```

### 2. 构建

```
npm run build
npm run release
```

При изменении PNG-иконки отправки обязательно меняйте имя файла (например,
`send-plane-v118.png` → `send-plane-v119.png`) и ссылку на него в
`src/pages/index/index.ux`: часы кэшируют ресурсы по имени файла.

### 4. 代码规范化配置
代码规范化可以帮助开发者在git commit前进行代码校验、格式化、commit信息校验

使用前提：必须先关联git

macOS or Linux
```
sh husky.sh
```

windows
```
./husky.sh
```


## 了解更多

你可以通过我们的[官方文档](https://iot.mi.com/vela/quickapp)熟悉和了解快应用。

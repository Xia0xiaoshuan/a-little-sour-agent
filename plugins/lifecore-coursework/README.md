# 学习通插件

插件提供只读工具 `coursework_list`，读取当前项目的本地作业镜像，支持按课程筛选和查看已交作业。现有工作台仍负责同步和保存草稿。

手动安装时，在仓库根目录运行以下命令。需要 JDK 21 或更高版本。

```powershell
mvn -B install -DskipTests
mvn -B -f plugins/lifecore-coursework/pom.xml package
New-Item -ItemType Directory -Force extensions/lib
Copy-Item plugins/lifecore-coursework/target/lifecore-coursework-0.1.0-SNAPSHOT.jar extensions/lib/lifecore-coursework.jar
```

启动智能体时，工作区的 `extensions/lib/` 中有此 JAR 即可使用。使用其他工作区时，把 JAR 放进该工作区的同名目录。

# 使用 Java 25 运行已打包的 JAR
FROM eclipse-temurin:25-jre

# 设置工作目录
WORKDIR /app

# 复制Maven构建结果到镜像中
COPY koomer-server/target/koomer-server.jar /app/koomer-server.jar

# 暴露应用端口
EXPOSE 10808

# 使用绝对路径，避免部署时覆盖 PATH 或工作目录导致启动失败
ENTRYPOINT ["/opt/java/openjdk/bin/java", "-jar", "/app/koomer-server.jar"]
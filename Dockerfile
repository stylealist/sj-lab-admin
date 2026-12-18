FROM eclipse-temurin:17-jdk-alpine

WORKDIR /app

# 빌드된 JAR 파일을 복사 (먼저 mvnw.cmd clean package 필요)
COPY target/sj-lab-admin.jar /app/sj-lab-admin.jar

# 활성 프로파일, DB 접속 정보(ADMIN_DB_*)는 helm/Secret 에서 주입. 관리자 판정은 QFieldCloud 조직 admin 역할(로그인 서버가 확인)
ENTRYPOINT ["java", "-jar", "/app/sj-lab-admin.jar"]

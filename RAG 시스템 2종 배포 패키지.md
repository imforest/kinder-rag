#!/bin/bash
set -e

echo "=================================================================="
echo " 엔터프라이즈 RAG 시스템 2종 배포 패키지 (tar.gz) 자동 생성기"
echo "=================================================================="

# 작업용 임시 빌드 폴더 초기화
rm -rf dist_build
mkdir -p dist_build/rag-springboot-opc/src/main/java/com/enterprise/rag
mkdir -p dist_build/rag-springboot-opc/src/main/resources
mkdir -p dist_build/rag-springboot-opc/src/main/webapp/WEB-INF/views/user
mkdir -p dist_build/rag-springboot-opc/src/main/webapp/WEB-INF/views/admin
mkdir -p dist_build/rag-hf-bgem3

# ------------------------------------------------------------------
# 1. Spring Boot (OPC Linux 배포용) 디렉토리 조립
# ------------------------------------------------------------------
echo "[1/2] Spring Boot (OPC Linux용) 소스 조립 중..."

cp RagEnterpriseApplication.java dist_build/rag-springboot-opc/src/main/java/com/enterprise/rag/
cp searchQa.jsp dist_build/rag-springboot-opc/src/main/webapp/WEB-INF/views/user/
cp chunkManager.jsp dist_build/rag-springboot-opc/src/main/webapp/WEB-INF/views/admin/

# pom.xml 생성 (JDK 11 + Spring Boot 2.7.18 + Lucene 9.12.0 + OpenDataLoader + JSP)
cat << 'EOF' > dist_build/rag-springboot-opc/pom.xml
<?xml version="1.0" encoding="UTF-8"?>
<project xmlns="http://maven.apache.org/POM/4.0.0"
         xmlns:xsi="http://www.w3.org/2001/XMLSchema-instance"
         xsi:schemaLocation="http://maven.apache.org/POM/4.0.0 https://maven.apache.org/xsd/maven-4.0.0.xsd">
    <modelVersion>4.0.0</modelVersion>
    <parent>
        <groupId>org.springframework.boot</groupId>
        <artifactId>spring-boot-starter-parent</artifactId>
        <version>2.7.18</version>
        <relativePath/>
    </parent>

    <groupId>com.enterprise</groupId>
    <artifactId>rag-enterprise</artifactId>
    <version>1.0.0</version>
    <packaging>jar</packaging>

    <properties>
        <java.version>11</java.version>
        <lucene.version>9.12.0</lucene.version>
    </properties>

    <dependencies>
        <dependency>
            <groupId>org.springframework.boot</groupId>
            <artifactId>spring-boot-starter-web</artifactId>
        </dependency>
        <!-- JSP 및 JSTL 지원 -->
        <dependency>
            <groupId>org.apache.tomcat.embed</groupId>
            <artifactId>tomcat-embed-jasper</artifactId>
        </dependency>
        <dependency>
            <groupId>javax.servlet</groupId>
            <artifactId>jstl</artifactId>
        </dependency>
        <!-- Apache Lucene 9.12.0 (JDK 11 호환 벡터 검색 + 한국어 Nori 분석기) -->
        <dependency>
            <groupId>org.apache.lucene</groupId>
            <artifactId>lucene-core</artifactId>
            <version>${lucene.version}</version>
        </dependency>
        <dependency>
            <groupId>org.apache.lucene</groupId>
            <artifactId>lucene-analysis-common</artifactId>
            <version>${lucene.version}</version>
        </dependency>
        <dependency>
            <groupId>org.apache.lucene</groupId>
            <artifactId>lucene-analysis-nori</artifactId>
            <version>${lucene.version}</version>
        </dependency>
        <dependency>
            <groupId>org.apache.lucene</groupId>
            <artifactId>lucene-queryparser</artifactId>
            <version>${lucene.version}</version>
        </dependency>
        <!-- OpenDataLoader Java PDF 파싱 라이브러리 -->
        <dependency>
            <groupId>org.opendataloader</groupId>
            <artifactId>opendataloader-pdf-core</artifactId>
            <version>1.0.0</version>
        </dependency>
        <dependency>
            <groupId>org.projectlombok</groupId>
            <artifactId>lombok</artifactId>
            <optional>true</optional>
        </dependency>
    </dependencies>

    <build>
        <plugins>
            <plugin>
                <groupId>org.springframework.boot</groupId>
                <artifactId>spring-boot-maven-plugin</artifactId>
            </plugin>
        </plugins>
    </build>
</project>
EOF

# 운영 설정 파일 (application-prod.properties) 생성
cat << 'EOF' > dist_build/rag-springboot-opc/src/main/resources/application-prod.properties
server.port=8080
spring.mvc.view.prefix=/WEB-INF/views/
spring.mvc.view.suffix=.jsp

# 데이터 및 Lucene 영구 저장 경로 (OPC Linux 디스크)
rag.watch.folder=/data/enterprise/regulations/pdf
lucene.index.dir=/data/enterprise/lucene_index
lucene.faq.dir=/data/enterprise/lucene_faq_index

# Hugging Face Router (Gemma4 31B) 연동 설정
ai.gemma4.url=https://router.huggingface.co/v1/chat/completions
ai.gemma4.model=google/gemma-4-31b-it
ai.gemma4.api-key=hf_YOUR_HUGGINGFACE_TOKEN

# Hugging Face Space (BGE-M3) 연동 설정
ai.bgem3.base-url=https://YOUR-ORG-BGE-M3.hf.space
ai.bgem3.api-key=hf_YOUR_HUGGINGFACE_TOKEN
EOF

# OPC Linux 서버 원클릭 설치/기동 스크립트 포함
cat << 'EOF' > dist_build/rag-springboot-opc/install_opc.sh
#!/bin/bash
set -e
sudo mkdir -p /opt/rag-app /data/enterprise/regulations/pdf /data/enterprise/lucene_index /data/enterprise/lucene_faq_index
sudo chown -R $USER:$USER /opt/rag-app /data/enterprise

mvn clean package -DskipTests
cp target/rag-enterprise-1.0.0.jar /opt/rag-app/rag-enterprise.jar
cp src/main/resources/application-prod.properties /opt/rag-app/application-prod.properties

echo "빌드 및 복사 완료! 아래 명령어로 백그라운드 실행하세요:"
echo "nohup java -Xms2g -Xmx4g -jar /opt/rag-app/rag-enterprise.jar --spring.config.location=file:/opt/rag-app/application-prod.properties > /opt/rag-app/app.log 2>&1 &"
EOF
chmod +x dist_build/rag-springboot-opc/install_opc.sh

# ------------------------------------------------------------------
# 2. Hugging Face Space (BGE-M3 추론 서버용) 디렉토리 조립
# ------------------------------------------------------------------
echo "[2/2] Hugging Face Space (BGE-M3용) 소스 조립 중..."

cp app.py dist_build/rag-hf-bgem3/

cat << 'EOF' > dist_build/rag-hf-bgem3/requirements.txt
fastapi==0.115.0
uvicorn==0.30.6
pydantic==2.9.2
FlagEmbedding==1.2.11
torch>=2.2.0
transformers>=4.44.0
EOF

cat << 'EOF' > dist_build/rag-hf-bgem3/Dockerfile
FROM python:3.10-slim
WORKDIR /app
COPY requirements.txt .
RUN pip install --no-cache-dir -r requirements.txt
COPY app.py .
EXPOSE 7860
CMD ["uvicorn", "app:app", "--host", "0.0.0.0", "--port", "7860"]
EOF

# ------------------------------------------------------------------
# 3. 최종 2개 tar.gz 아카이브 압축 생성
# ------------------------------------------------------------------
cd dist_build
tar -czvf ../rag-springboot-opc.tar.gz rag-springboot-opc
tar -czvf ../rag-hf-bgem3.tar.gz rag-hf-bgem3
cd ..

echo "=================================================================="
echo " 배포 패키지 2종 생성 완료!"
echo " 1) rag-springboot-opc.tar.gz  (OPC Linux 서버 업로드 후 압축 해제)"
echo " 2) rag-hf-bgem3.tar.gz        (Hugging Face Space 업로드용)"
echo "=================================================================="

# VideoRec public demo image (Render free Web Service).
# Source lives on main. This branch adds only the prebuilt jar and compact demo H2 DB.
FROM eclipse-temurin:21-jre

WORKDIR /app

COPY deploy/video-rec.jar /app/video-rec.jar
COPY deploy/data /app/.local/dbcompact

EXPOSE 10000

# Render injects PORT (10000 by default). Flags keep the app inside the 512 MB free instance.
CMD ["sh", "-c", "exec java -Xms64m -Xmx256m -Xss512k -XX:MaxMetaspaceSize=96m -XX:ReservedCodeCacheSize=32m -XX:MaxDirectMemorySize=16m -XX:+UseSerialGC -Dfile.encoding=UTF-8 -Duser.timezone=UTC -jar /app/video-rec.jar --server.port=${PORT:-10000} --server.tomcat.threads.max=50 --server.tomcat.threads.min-spare=5 --videorec.data-dir=.local/dbcompact --videorec.bootstrap.enabled=false"]

# Importing JDK and copying required files
FROM eclipse-temurin:21-jdk AS build
WORKDIR /app
COPY pom.xml .
COPY src src

# Copy Maven wrapper
COPY mvnw .
COPY .mvn .mvn

# Set execution permission for the Maven wrapper
RUN chmod +x ./mvnw
RUN ./mvnw clean package -DskipTests

# Stage 2: Create the final Docker image using OpenJDK 19
FROM eclipse-temurin:21-jdk
VOLUME /tmp

# Copy the JAR from the build stage
COPY --from=build /app/target/*.jar app.jar
ENTRYPOINT ["java","-jar","/app.jar"]
EXPOSE 8080

# FROM maven:3.9-eclipse-temurin-21 AS build
# WORKDIR /app
# COPY pom.xml .
# COPY src src

# # Reuse successful downloads if Maven Central interrupts a transfer.
# RUN --mount=type=cache,target=/root/.m2/repository,sharing=locked \
#     for attempt in 1 2 3; do \
#         mvn -B -ntp -U package -DskipTests && exit 0; \
#         if [ "$attempt" = 3 ]; then exit 1; fi; \
#         sleep $((attempt * 5)); \
#     done

# FROM eclipse-temurin:21-jdk
# VOLUME /tmp
# COPY --from=build /app/target/*.jar /app.jar
# EXPOSE 8080
# ENTRYPOINT ["java","-jar","/app.jar"]

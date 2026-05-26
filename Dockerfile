# Stage 1: Build the Maven application
FROM maven:3.8.5-openjdk-17-slim AS build
WORKDIR /app
COPY pom.xml .
COPY src ./src
RUN mvn clean package -DskipTests

# Stage 2: Runtime image
FROM openjdk:17-slim
WORKDIR /app
COPY --from=build /app/target/*.jar app.jar

# Expose port 8000 matching the Spring Boot application configuration
EXPOSE 8000

# Run the spring-boot jar file
ENTRYPOINT ["java", "-jar", "app.jar"]

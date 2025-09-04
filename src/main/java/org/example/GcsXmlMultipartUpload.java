package org.example;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.io.*;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;

/**
 * Performs a multipart upload to Google Cloud Storage using the S3-compatible XML API.
 * This code uses only standard Java libraries and does not require any external SDKs.
 */
public class GcsXmlMultipartUpload {

  // --- Configuration: Replace with your details ---
  private static final String BUCKET_NAME = "shreyassinha";
  private static final String OBJECT_NAME = "5mb"; // The name for the object in GCS
  private static final String FILE_PATH = "5mb-examplefile-com.txt"; // The local file to upload

  // Add HMAC keys from GCS Settings > Interoperability

  // --- End Configuration ---

  private static final String GCS_ENDPOINT = "https://storage.googleapis.com";
  private static final HttpClient httpClient = HttpClient.newHttpClient();

  // A simple record to hold the PartNumber and its corresponding ETag.
  //private record PartETag(int partNumber, String etag) {}

  public static void main(String[] args) {
    if ("your-gcs-bucket-name".equals(BUCKET_NAME) || "your-gcs-hmac-access-key".equals(GOOGLE_ACCESS_KEY)) {
      System.err.println("Please update the configuration variables in the code.");
      return;
    }
    File file = new File(FILE_PATH);
    if (!file.exists()) {
      System.err.println("File not found at: " + FILE_PATH);
      return;
    }
    final long partSize = 5 * 1024 * 1024;
    String uploadId = null;
    List<PartETag> partETags = new ArrayList<>();
    try {
      System.out.println("1. Initiating multipart upload for " + OBJECT_NAME);
      uploadId = initiateUpload();
      System.out.println("   -> Success. Upload ID: " + uploadId);
      System.out.println("\n2. Uploading parts...");
      long filePosition = 0;
      for (int i = 1; filePosition < file.length(); i++) {
        long currentPartSize = Math.min(partSize, file.length() - filePosition);
        byte[] partData = readPart(file, filePosition, (int) currentPartSize);
        System.out.printf("   -> Uploading Part #%d (size: %d bytes)\n", i, currentPartSize);
        String etag = uploadPart(uploadId, i, partData);
        partETags.add(new PartETag(i, etag));
        System.out.printf("      -> Success. ETag: %s\n", etag);
        filePosition += currentPartSize;
      }
      System.out.println("\n3. Completing multipart upload...");
      completeUpload(uploadId, partETags);
      System.out.println("   -> ✅ Upload successful!");
    } catch (Exception e) {
      System.err.println("❌ An error occurred: " + e.getMessage());
      e.printStackTrace();
      if (uploadId != null) {
        System.err.println("\nAborting multipart upload...");
        try {
          abortUpload(uploadId);
          System.err.println("   -> Abort successful.");
        } catch (Exception abortException) {
          System.err.println("   -> Failed to abort upload: " + abortException.getMessage());
        }
      }
    }
  }

  private static String initiateUpload() throws IOException {
    String resourcePath = "/" + BUCKET_NAME + "/" + OBJECT_NAME;
    String uri = GCS_ENDPOINT + resourcePath + "?uploads";
    String date = getRfc1123Date();
    String contentType = "application/x-www-form-urlencoded";
    // GCS Signature Rule #1: The '?uploads' query string IS included for the initiate request.
    String signature = signRequest("POST", "", contentType, date, resourcePath + "?uploads");
    String authHeader = "GOOG1 " + GOOGLE_ACCESS_KEY + ":" + signature;

    HttpURLConnection connection = (HttpURLConnection) new URL(uri).openConnection();
    connection.setRequestMethod("POST");
    connection.setRequestProperty("Date", date);
    connection.setRequestProperty("Authorization", authHeader);
    connection.setRequestProperty("Content-Type", contentType);
    connection.setFixedLengthStreamingMode(0);
    connection.setDoOutput(true);

    if (connection.getResponseCode() != 200) {
      String error = readStream(connection.getErrorStream());
      throw new RuntimeException("Failed to initiate upload: " + connection.getResponseCode() + " " + error);
    }

    String responseBody = readStream(connection.getInputStream());
    String uploadIdTag = "<UploadId>";
    int start = responseBody.indexOf(uploadIdTag) + uploadIdTag.length();
    int end = responseBody.indexOf("</UploadId>");
    return responseBody.substring(start, end);
  }

  private static String uploadPart(String uploadId, int partNumber, byte[] partData) throws IOException {
    String resourcePath = "/" + BUCKET_NAME + "/" + OBJECT_NAME;
    String queryString = "?partNumber=" + partNumber + "&uploadId=" + uploadId;
    String uri = GCS_ENDPOINT + resourcePath + queryString;
    String date = getRfc1123Date();
    String contentType = "application/octet-stream";
    // GCS Signature Rule #2: The query string IS NOT included for the PUT part request.
    String signature = signRequest("PUT", "", contentType, date, resourcePath);

    String authHeader = "GOOG1 " + GOOGLE_ACCESS_KEY + ":" + signature;

    HttpURLConnection connection = (HttpURLConnection) new URL(uri).openConnection();
    connection.setRequestMethod("PUT");
    connection.setRequestProperty("Date", date);
    connection.setRequestProperty("Authorization", authHeader);
    connection.setRequestProperty("Content-Type", contentType);
    connection.setFixedLengthStreamingMode(partData.length);
    connection.setDoOutput(true);

    try (OutputStream os = connection.getOutputStream()) {
      os.write(partData);
    }

    if (connection.getResponseCode() != 200) {
      String error = readStream(connection.getErrorStream());
      throw new RuntimeException("Failed to upload part " + partNumber + ": " + connection.getResponseCode() + " " + error);
    }
    return connection.getHeaderField("ETag");
  }

  private static void completeUpload(String uploadId, List<PartETag> partETags) throws IOException, NoSuchAlgorithmException {
    String resourcePath = "/" + BUCKET_NAME + "/" + OBJECT_NAME;
    String queryString = "?uploadId=" + uploadId;
    String uri = GCS_ENDPOINT + resourcePath + queryString;

    StringBuilder xmlBodyBuilder = new StringBuilder("<CompleteMultipartUpload>\n");
    for (PartETag part : partETags) {
      xmlBodyBuilder.append("  <Part>\n");
      xmlBodyBuilder.append("    <PartNumber>").append(part.partNumber()).append("</PartNumber>\n");
      xmlBodyBuilder.append("    <ETag>").append(part.etag()).append("</ETag>\n");
      xmlBodyBuilder.append("  </Part>\n");
    }
    xmlBodyBuilder.append("</CompleteMultipartUpload>");
    byte[] xmlBodyBytes = xmlBodyBuilder.toString().getBytes(StandardCharsets.UTF_8);

    MessageDigest md = MessageDigest.getInstance("MD5");
    String contentMd5 = Base64.getEncoder().encodeToString(md.digest(xmlBodyBytes));
    String date = getRfc1123Date();
    String contentType = "application/xml";

    // GCS Signature Rule #3: The query string IS NOT included for the POST complete request.
    String signature = signRequest("POST", contentMd5, contentType, date, resourcePath);
    String authHeader = "GOOG1 " + GOOGLE_ACCESS_KEY + ":" + signature;

    HttpURLConnection connection = (HttpURLConnection) new URL(uri).openConnection();
    connection.setRequestMethod("POST");
    connection.setRequestProperty("Date", date);
    connection.setRequestProperty("Authorization", authHeader);
    connection.setRequestProperty("Content-Type", contentType);
    connection.setRequestProperty("Content-MD5", contentMd5);
    connection.setFixedLengthStreamingMode(xmlBodyBytes.length);
    connection.setDoOutput(true);

    try (OutputStream os = connection.getOutputStream()) {
      os.write(xmlBodyBytes);
    }

    if (connection.getResponseCode() != 200) {
      String error = readStream(connection.getErrorStream());
      throw new RuntimeException("Failed to complete upload: " + connection.getResponseCode() + " " + error);
    }
  }

  private static void abortUpload(String uploadId) throws IOException {
    String resourcePath = "/" + BUCKET_NAME + "/" + OBJECT_NAME;
    String queryString = "?uploadId=" + uploadId;
    String uri = GCS_ENDPOINT + resourcePath + queryString;
    String date = getRfc1123Date();

    // GCS Signature Rule #4: The query string IS NOT included for the DELETE abort request.
    String signature = signRequest("DELETE", "", "", date, resourcePath);

    String authHeader = "GOOG1 " + GOOGLE_ACCESS_KEY + ":" + signature;

    HttpURLConnection connection = (HttpURLConnection) new URL(uri).openConnection();
    connection.setRequestMethod("DELETE");
    connection.setRequestProperty("Date", date);
    connection.setRequestProperty("Authorization", authHeader);

    if (connection.getResponseCode() != 204) {
      String error = readStream(connection.getErrorStream());
      throw new RuntimeException("Failed to abort upload: " + connection.getResponseCode() + " " + error);
    }
  }

  private static String readStream(InputStream inputStream) throws IOException {
    if (inputStream == null) return "";
    StringBuilder response = new StringBuilder();
    try (BufferedReader reader = new BufferedReader(new InputStreamReader(inputStream))) {
      String line;
      while ((line = reader.readLine()) != null) {
        response.append(line);
      }
    }
    return response.toString();
  }

  private static String signRequest(String httpVerb, String contentMd5, String contentType, String date, String canonicalizedResource) {
    try {
      String stringToSign = httpVerb + "\n" + contentMd5 + "\n" + contentType + "\n" + date + "\n" + canonicalizedResource;
      Mac sha1Hmac = Mac.getInstance("HmacSHA1");
      SecretKeySpec secretKey = new SecretKeySpec(GOOGLE_SECRET_KEY.getBytes(StandardCharsets.UTF_8), "HmacSHA1");
      sha1Hmac.init(secretKey);
      byte[] signatureBytes = sha1Hmac.doFinal(stringToSign.getBytes(StandardCharsets.UTF_8));
      return Base64.getEncoder().encodeToString(signatureBytes);
    } catch (Exception e) {
      throw new RuntimeException("Failed to sign request", e);
    }
  }

  private static byte[] readPart(File file, long position, int size) throws IOException {
    byte[] buffer = new byte[size];
    try (FileInputStream fis = new FileInputStream(file)) {
      fis.getChannel().position(position);
      int bytesRead = fis.read(buffer, 0, size);
      if (bytesRead != size) {
        byte[] smallerBuffer = new byte[bytesRead];
        System.arraycopy(buffer, 0, smallerBuffer, 0, bytesRead);
        return smallerBuffer;
      }
    }
    return buffer;
  }

  private static String getRfc1123Date() {
    return DateTimeFormatter.RFC_1123_DATE_TIME.withZone(ZoneId.of("GMT")).format(ZonedDateTime.now());
  }
}

//private record PartETag(int partNumber, String etag) {}

class PartETag{
  int partNumber;

  String etag;

  public PartETag(int partNumber, String etag) {
    this.partNumber = partNumber;
    this.etag = etag;
  }

  public int partNumber() {
    return partNumber;
  }

  public void setPartNumber(int partNumber) {
    this.partNumber = partNumber;
  }

  public String etag() {
    return etag;
  }

  public void setEtag(String etag) {
    this.etag = etag;
  }
}
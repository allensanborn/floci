package io.floci.aws.services.sagemaker;

import io.floci.aws.services.sagemaker.SageMakerTransformBatches.AssembleMode;

import java.io.Closeable;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.RandomAccessFile;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The answers to the batches of a job, in the order they came in. They are kept in one temporary file, which closing
 * this removes, because the outputs are only stored at the end and can be of any size. It is no {@code FileChannel},
 * which an interrupted request would close for the other objects too.
 */
final class SageMakerTransformAnswers implements Closeable {

    private record Answer(long start, int length, boolean endsLine) {
    }

    private final Path path;
    private final RandomAccessFile file;

    private SageMakerTransformAnswers(Path path) throws IOException {
        this.path = path;
        this.file = new RandomAccessFile(path.toFile(), "rw");
    }

    static SageMakerTransformAnswers open() throws IOException {
        return new SageMakerTransformAnswers(Files.createTempFile("floci-sagemaker-transform-", ".out"));
    }

    ObjectAnswers ofObject() {
        return new ObjectAnswers();
    }

    /** Returns where the answer starts. */
    private synchronized long append(byte[] answer) throws IOException {
        long start = file.length();
        file.seek(start);
        file.write(answer);
        return start;
    }

    private synchronized int read(long position, byte[] buffer, int from, int length) throws IOException {
        file.seek(position);
        return file.read(buffer, from, length);
    }

    @Override
    public void close() throws IOException {
        file.close();
        Files.deleteIfExists(path);
    }

    /** The answers to the batches of one input object. */
    final class ObjectAnswers {

        private final Map<Integer, Answer> answers = new ConcurrentHashMap<>();

        /** Keeps the answer to the batch at {@code position}. Several threads may add theirs at the same time. */
        void add(int position, byte[] answer) throws IOException {
            answers.put(position, new Answer(append(answer), answer.length,
                    answer.length == 0 || answer[answer.length - 1] == '\n'));
        }

        /**
         * The first {@code count} answers one after the other by their position. With {@code LINE} each ends with a
         * newline, which is not added to one that is empty or has it already.
         */
        InputStream inOrder(int count, AssembleMode mode) {
            return new InputStream() {
                private int position;
                private int offset;

                @Override
                public int read() throws IOException {
                    byte[] one = new byte[1];
                    return read(one, 0, 1) < 0 ? -1 : one[0] & 0xff;
                }

                @Override
                public int read(byte[] buffer, int from, int length) throws IOException {
                    if (length == 0) {
                        return 0;
                    }
                    while (position < count) {
                        Answer answer = answers.get(position);
                        if (offset < answer.length()) {
                            int read = SageMakerTransformAnswers.this.read(answer.start() + offset, buffer, from,
                                    Math.min(length, answer.length() - offset));
                            if (read < 0) {
                                throw new EOFException("The answer to batch " + position + " is cut short");
                            }
                            offset += read;
                            return read;
                        }
                        position++;
                        offset = 0;
                        if (mode == AssembleMode.LINE && !answer.endsLine()) {
                            buffer[from] = '\n';
                            return 1;
                        }
                    }
                    return -1;
                }
            };
        }
    }
}

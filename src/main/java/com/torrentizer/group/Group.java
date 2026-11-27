package com.torrentizer.group;

import com.torrentizer.search.SearchService;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** A content group: the hashes selected from one search, with the query and filters that produced them. */
public final class Group {
    public final String id, name, query;
    public final List<String> fileTypes;
    public final SearchService.Size minSize, maxSize;
    public final long createdAt;
    public volatile GroupState state;
    public volatile boolean deleteData;
    /** Rename the finished download's file to the group name when it completes. */
    public volatile boolean renameFile;
    /** A background update (tracker scrape + exact-name search) is running. Not persisted. */
    public volatile boolean updating;
    /** Guarded by the GroupManager lock. */
    public final Map<String, Candidate> candidates = new LinkedHashMap<>();

    public Group(String id, String name, String query, List<String> fileTypes, SearchService.Size minSize, SearchService.Size maxSize,
                 GroupState state, boolean deleteData, long createdAt) {
        this.id = id;
        this.name = name;
        this.query = query;
        this.fileTypes = fileTypes == null ? List.of() : List.copyOf(fileTypes);
        this.minSize = minSize;
        this.maxSize = maxSize;
        this.state = state;
        this.deleteData = deleteData;
        this.createdAt = createdAt;
    }
}

package uniqorn.git;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.MessageDigest;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.LinkedList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.zip.DeflaterOutputStream;
import java.util.zip.Inflater;
import java.util.zip.InflaterInputStream;

import aeonics.data.Data;
import aeonics.entity.Registry;
import aeonics.entity.Storage;
import aeonics.http.Endpoint;
import aeonics.http.HttpException;
import aeonics.http.Endpoint.Rest;
import aeonics.manager.Config;
import aeonics.manager.Logger;
import aeonics.manager.Manager;
import aeonics.template.Factory;
import aeonics.template.Parameter;
import aeonics.util.ListUtils;
import aeonics.util.StringUtils;
import aeonics.util.Tuples.Quadruple;
import aeonics.util.Tuples.Single;
import aeonics.util.Tuples.Triple;
import aeonics.util.Tuples.Tuple;
import uniqorn.Api;
import uniqorn.Workspace;

public class Git
{
	/**
	 * Returns the storage for the git repository
	 * @return the storage for the git repository, or null if not defined
	 */
	public static Storage.Type store()
	{
		return Registry.of(Storage.class).get(Manager.of(Config.class).get(Git.class, "storage").asString());
	}
	
	/**
	 * Returns the root path of the git repository in the storage
	 * @return the root path of the git repository in the storage, or null if not defined
	 */
	public static String root()
	{
		return Manager.of(Config.class).get(Git.class, "root").asString();
	}
	
	/**
	 * A bare repository contains no working directory and consists only of Git's internal data:
	 * <ul>
	 *   <li><b>HEAD</b> – points to the default branch (e.g. {@code refs/heads/main}). This is static and never changes.</li>
	 *   <li><b>objects/</b> – stores all Git objects: blobs (files), trees (directories), and commits.</li>
	 *   <li><b>refs/</b> – contains named references to objects:
	 *	 <ul>
	 *	   <li>{@code refs/heads/} – branches (points to a commit object)</li>
	 *	   <li>{@code refs/tags/} – tags (points to a tag or commit object)</li>
	 *	 </ul>
	 *   </li>
	 * </ul>
	 * <p>All data is content-addressed using SHA-1 object IDs. Commits reference trees, which reference blobs,
	 * forming the full repository history and file structure.</p>
	 * 
	 * <p>Object details</p>
	 * <ul>
	 *	<li><b>blob</b>: the complete file content</li>
	 *	<li><b>tree</b>: points to blob objects (files in that directory), and other tree objects (subdirectories), and includes metadata</li>
	 *	<li><b>commit</b>: one tree object, optional parent commit objects, and includes metadata</li>
	 *	<li><b>tag</b>: points to a commit object and includes metadata</li>
	 * </ul>
	 */
	public static class Bare
	{
		private static final Set<String> objectTypes = Set.of("blob", "tree", "commit", "tag");
		
		/**
		 * Returns the list of branches in the default bare Git repository.
		 *
		 * @return a list of branch names
		 */
		public static List<String> branches() { return branches(store(), root()); }

		/**
		 * Returns the list of branches in a bare Git repository.
		 *
		 * @param store the storage backend
		 * @param root the root path of the bare Git repository
		 * @return a list of branch names
		 */
		public static List<String> branches(Storage.Type store, String root)
		{
			root = Storage.normalize(root);
			String path = root + "/refs/heads";
			return store.tree(path).stream()
				.filter(name -> !name.endsWith("/")) // skip directories
				.collect(Collectors.toList());
		}
		
		/**
		 * Returns the list of tags in a bare Git repository.
		 *
		 * @param store the storage backend
		 * @param root the root path of the bare Git repository
		 * @return a list of branch names
		 */
		public static List<String> tags(Storage.Type store, String root)
		{
			root = Storage.normalize(root);
			String path = root + "/refs/tags";
			return store.tree(path).stream()
				.filter(name -> !name.endsWith("/")) // skip directories
				.collect(Collectors.toList());
		}
		
		/**
		 * Fetches a Git object content from the default repository.
		 *
		 * @param type the Git object type ("blob", "tree", "commit", "tag")
		 * @param sha the SHA-1 object ID (40-character hex string)
		 * @return the raw unwrapped content, or null if the object is not found
		 */
		public static byte[] content(String type, String sha) { return content(store(), root(), type, sha); }

		/**
		 * Fetches a Git object content from the repository.
		 *
		 * @param store the storage backend
		 * @param root the root path of the bare Git repository
		 * @param type the Git object type ("blob", "tree", "commit", "tag")
		 * @param sha the SHA-1 object ID (40-character hex string)
		 * @return the raw unwrapped content, or null if the object is not found
		 */
		public static byte[] content(Storage.Type store, String root, String type, String sha)
		{
			if( type == null || !objectTypes.contains(type) )
				throw new IllegalArgumentException("Invalid object type: " + type);
			
			Tuple<String, byte[]> match = object(store, root, sha);
			if( match == null ) return null;
			
			if( !match.a.equals(type) )
				throw new IllegalArgumentException("Object type mismatch: expected " + type + ", found " + match.a);
	
			return match.b;
		}
		
		/**
		 * Fetches a Git object from the repository.
		 *
		 * @param sha the SHA-1 object ID (40-character hex string)
		 * @return a tuple with the object type and the raw unwrapped content, or null if the object is not found
		 */
		public static Tuple<String, byte[]> object(String sha) { return object(store(), root(), sha); }

		/**
		 * Fetches a Git object from the repository.
		 *
		 * @param store the storage backend
		 * @param root the root path of the bare Git repository
		 * @param sha the SHA-1 object ID (40-character hex string)
		 * @return a tuple with the object type and the raw unwrapped content, or null if the object is not found
		 */
		public static Tuple<String, byte[]> object(Storage.Type store, String root, String sha)
		{
			if( sha == null || sha.length() != 40 || !StringUtils.isHexa(sha) )
				throw new IllegalArgumentException("Invalid hash: " + sha);
			
			String path = sha2path(root, sha);
			
			byte[] zipped = store.get(path);
			if( zipped == null ) return null;
			
			try( InputStream raw = new InflaterInputStream(new ByteArrayInputStream(zipped)) )
			{
				ByteArrayOutputStream tmp = new ByteArrayOutputStream();
				int b;
				while( (b = raw.read()) != -1 && b != 0 )
					tmp.write(b);
	
				String header = new String(tmp.toByteArray(), StandardCharsets.UTF_8);
				String[] parts = header.split(" ");
				String type = parts[0];
				if( !objectTypes.contains(type) )
					throw new IllegalArgumentException("Invalid object type: " + type);
	
				int size = Integer.parseInt(parts[1]);
				byte[] body = raw.readAllBytes();
				if( body.length != size )
					throw new IllegalArgumentException("Object size mismatch: expected " + size + ", got " + body.length);
	
				return Tuple.of(type, body);
			}
			catch(Exception e)
			{
				throw new RuntimeException(e.getMessage(), e);
			}
		}
		
		/**
		 * Lists all files and directories at current head.
		 * All paths are absolute path starting with "/".
		 * 
		 * @return the list of all entries. Directories are suffixed by "/" character.
		 */
		public static List<String> list() { return list(store(), root(), null); }

		/**
		 * Lists all files and directories at the specified ref point (branch/tag).
		 * All paths are absolute path starting with "/".
		 * 
		 * @param ref the branch or tag name
		 * @return the list of all entries. Directories are suffixed by "/" character.
		 */
		public static List<String> list(String ref) { return list(store(), root(), ref); }
		
		/**
		 * Lists all files and directories at the specified ref point (branch/tag).
		 * All paths are absolute path starting with "/".
		 * 
		 * @param store the storage backend
		 * @param root the root path of the bare Git repository
		 * @param ref the branch or tag name. It must be a valid branch or tag name. If null, the git HEAD is used.
		 * @return the list of all entries. Directories are suffixed by "/" character.
		 */
		public static List<String> list(Storage.Type store, String root, String ref)
		{
			String tree = latestTree(store, root, ref);
			if( tree == null ) throw new IllegalArgumentException("No tree in commit");
			
			List<String> list = new ArrayList<>();
			list.addAll(listRecursive(store, root, tree, null).keySet());
			return list;
		}
		
		/**
		 * Finds the sha of the first tree of the specified branch/tag
		 * 
		 * @param store the storage backend
		 * @param root the root path of the bare Git repository
		 * @param ref the branch or tag name. It must be a valid branch or tag name. If null, the git HEAD is used.
		 * @return the sha of the root tree object, or null if not found
		 */
		public static String latestTree(Storage.Type store, String root, String ref)
		{
			String sha = latestCommit(store, root, ref);
			if( sha == null ) return null;
			Tuple<String, byte[]> obj = object(store, root, sha);
			if( obj == null ) return null;
			
			// find the root tree (directory) from the commit
			String commit = new String(obj.b, StandardCharsets.ISO_8859_1);
			for( String line : commit.split("\n") )
			{
				if( line.startsWith("tree ") )
				{
					return line.substring(5).trim();
				}
			}
			
			return null;
		}
		
		/**
		 * Finds the sha of the latest commit of the specified branch/tag
		 * 
		 * @param store the storage backend
		 * @param root the root path of the bare Git repository
		 * @param ref the branch or tag name. It must be a valid branch or tag name. If null, the git HEAD is used.
		 * @return the sha of the root tree object, or null if not found
		 */
		public static String latestCommit(Storage.Type store, String root, String ref)
		{
			root = Storage.normalize(root);
			if( ref == null || ref.isBlank() )
			{
				String head = store.getString(root + "/HEAD");
				if( head == null || !head.startsWith("ref: "))
					throw new IllegalStateException("HEAD is not a symbolic ref: " + head);
				ref = head.split("/")[2];
			}
			
			String sha = store.getString(root + "/refs/heads/" + ref);
			if( sha == null ) sha = store.getString(root + "/refs/tags/" + ref);
			if( sha == null ) throw new IllegalArgumentException("Invalid ref: " + ref);
			if( sha.length() != 40 || !StringUtils.isHexa(sha) ) throw new IllegalArgumentException("Invalid ref sha: " + sha);
			if( sha.equals("0000000000000000000000000000000000000000") ) return null;
			
			// find the first commit it points to
			Tuple<String, byte[]> obj = object(store, root, sha);
			if( obj == null ) throw new IllegalArgumentException("Git object not found: " + sha);
			if( obj.a.equals("tag") )
			{
				// resolve the tag object
				String tag = new String(obj.b, StandardCharsets.ISO_8859_1);
				boolean found = false;
				for( String line : tag.split("\n") )
				{
					if( line.startsWith("object ") )
					{
						sha = line.substring(7).trim();
						obj = object(store, root, sha);
						found = true;
						break;
					}
				}
				if( !found ) throw new IllegalArgumentException("Invalid tag object: " + sha);
			}
			if( !obj.a.equals("commit") )
				throw new IllegalArgumentException("Ref does not point to a commit (found type: " + obj.a + ")");
			
			return sha;
		}
		
		/**
		 * Returns a recursive map of all directories and files with associated sha, starting from a tree sha.
		 * 
		 * @param store the storage backend
		 * @param root the root path of the bare Git repository
		 * @param sha the recursion starting point tree sha
		 * @param prefix the path prefix of the current directory
		 * @return a recursive map of all directories and files with associated sha. Directories are suffixed with the '/' character.
		 */
		public static Map<String, String> listRecursive(Storage.Type store, String root, String sha, String prefix)
		{
			Tuple<String, byte[]> obj = object(store, root, sha);
			if( obj == null || !obj.a.equals("tree") )
				throw new IllegalArgumentException("Invalid tree object: " + sha);
			if( prefix == null || prefix.isBlank() ) prefix = "";
			
			Map<String, String> entries = new HashMap<>();
			
			int i = 0, mark = 0;
			while( i < obj.b.length )
			{
				// =========== PARSE FILE MODE
				mark = i;
				while( obj.b[i] != ' ' ) i++;
				String mode = new String(obj.b, mark, i - mark, StandardCharsets.US_ASCII);
				i++; // skip space
				
				// =========== PARSE FILE NAME
				mark = i;
				while( obj.b[i] != 0 ) i++;
				String name = new String(obj.b, mark, i - mark, StandardCharsets.ISO_8859_1);
				i++; // skip \0
				
				// =========== PARSE FILE SHA
				if( i + 20 > obj.b.length) throw new IllegalArgumentException("Corrupted tree object");
				sha = sha2hex(obj.b, i);
				i += 20;
				
				String path = prefix + "/" + name;
				if( mode.startsWith("04") || mode.startsWith("4") )
				{
					entries.put(path + "/", sha);
					entries.putAll(listRecursive(store, root, sha, path));
				}
				else if( mode.startsWith("10") )
					entries.put(path, sha);
				else
					; // ignore : not a regular file
			}
			
			return entries;
		}
		
		/**
		 * Resolves the SHA of a file at the given path in the HEAD.
		 *
		 * @param path the file path to resolve
		 * @return the SHA of the blob, or null if not found or not a file
		 */
		public static String findFile(String path) { return findFile(store(), root(), path, null); }
		
		/**
		 * Resolves the SHA of a file at the given path inside the specified branch or tag.
		 *
		 * @param store the storage backend
		 * @param root the root path of the bare Git repository
		 * @param path the file path to resolve
		 * @param ref the branch or tag name. It must be a valid branch or tag name. If null, the git HEAD is used.
		 * @return the SHA of the blob, or null if not found or not a file
		 */
		public static String findFile(Storage.Type store, String root, String path, String ref)
		{
			Triple<String, String, String> entry = findEntry(store, root, path, ref);
			if( entry == null || !entry.a.startsWith("10") ) return null;
			return entry.c;
		}
		
		/**
		 * Resolves the SHA of a folder and return the matching tree object
		 * 
		 * @param store the storage backend
		 * @param root the root path of the bare Git repository
		 * @param path the folder path to resolve
		 * @param ref the branch or tag name. It must be a valid branch or tag name. If null, the git HEAD is used.
		 * @return the SHA of the tree, or null if not found or not a folder
		 */
		public static String findFolder(String path) { return findFolder(store(), root(), path, null); }
		
		/**
		 * Resolves the SHA of a folder and return the matching tree object
		 * 
		 * @param store the storage backend
		 * @param root the root path of the bare Git repository
		 * @param path the folder path to resolve
		 * @param ref the branch or tag name. It must be a valid branch or tag name. If null, the git HEAD is used.
		 * @return the SHA of the tree, or null if not found or not a folder
		 */
		public static String findFolder(Storage.Type store, String root, String path, String ref)
		{
			Triple<String, String, String> entry = findEntry(store, root, path, ref);
			if( entry == null || !entry.a.endsWith("40000") ) return null;
			return entry.c;
		}
		
		/**
		 * Resolves the SHA of an entry and return the matching tree triple (mode, name, sha)
		 * 
		 * @param store the storage backend
		 * @param root the root path of the bare Git repository
		 * @param path the folder path to resolve
		 * @param ref the branch or tag name. It must be a valid branch or tag name. If null, the git HEAD is used.
		 * @return the tree triple (mode, name, sha), or null if not found
		 */
		public static Triple<String, String, String> findEntry(String path) { return findEntry(store(), root(), path, null); }
		
		/**
		 * Resolves the SHA of an entry and return the matching tree triple (mode, name, sha)
		 * 
		 * @param store the storage backend
		 * @param root the root path of the bare Git repository
		 * @param path the folder path to resolve
		 * @param ref the branch or tag name. It must be a valid branch or tag name. If null, the git HEAD is used.
		 * @return the tree triple (mode, name, sha), or null if not found
		 */
		public static Triple<String, String, String> findEntry(Storage.Type store, String root, String path, String ref)
		{
			path = Storage.normalize(path);
			
			String treeSha = latestTree(store, root, ref);
			if( treeSha == null ) return null;
			
			Tuple<String, byte[]> obj = object(store, root, treeSha);
			if( obj == null || !obj.a.equals("tree") ) return null;
			
			LinkedList<String> parts = new LinkedList<>();
			for( String s : StringUtils.split(path, "/") ) parts.add(s);
			
			while( !parts.isEmpty() )
			{
				String target = parts.removeFirst();
				
				int i = 0, mark;
				boolean matched = false;
				while( i < obj.b.length )
				{
					// =========== PARSE FILE MODE
					mark = i;
					while( i < obj.b.length && obj.b[i] != ' ' ) i++;
					if( i >= obj.b.length ) throw new IllegalArgumentException("Corrupted tree: missing space after mode");
					String mode = new String(obj.b, mark, i - mark, StandardCharsets.US_ASCII);
					i++; // skip space
					
					// =========== PARSE FILE NAME
					mark = i;
					while( i < obj.b.length && obj.b[i] != 0 ) i++;
					if( i >= obj.b.length ) throw new IllegalArgumentException("Corrupted tree: missing NUL after name");
					String name = new String(obj.b, mark, i - mark, StandardCharsets.ISO_8859_1);
					i++; // skip \0
					
					// =========== PARSE FILE SHA
					if( i + 20 > obj.b.length) throw new IllegalArgumentException("Corrupted tree object");
					String sha = sha2hex(obj.b, i);
					i += 20;
					
					if( !target.equals(name) ) continue;
					if( parts.isEmpty() ) return Triple.of(mode, name, sha);
					
					if( !mode.startsWith("04") && !mode.startsWith("4") ) return null; // not found
					
					Tuple<String, byte[]> child = object(store, root, sha);
					if( child == null || !"tree".equals(child.a) ) throw new IllegalArgumentException("Corrupted tree: entry not a tree");
					obj = child; // descend
					matched = true;
					break;
				}
				if( !matched ) return null;
			}
			
			// not found
			return null;
		}
		
		/**
		 * Fetches a file content as it is at the head
		 * 
		 * @param path the file path
		 * @return the file content or null if the file does not exist 
		 */
		public static byte[] file(String path) { return file(store(), root(), path, null); }

		/**
		 * Fetches a file content as it is at the head
		 * 
		 * @param store the storage backend
		 * @param root the root path of the bare Git repository
		 * @param path the file path
		 * @return the file content or null if the file does not exist 
		 */
		public static byte[] file(Storage.Type store, String root, String path) { return file(store, root, path, null); }
		
		/**
		 * Fetches a file content as it was at the specified ref point (branch/tag)
		 * 
		 * @param store the storage backend
		 * @param root the root path of the bare Git repository
		 * @param path the file path
		 * @param ref the branch or tag name. It must be a valid branch or tag name. If null, the git HEAD is used.
		 * @return the file content or null if the file does not exist 
		 */
		public static byte[] file(Storage.Type store, String root, String path, String ref)
		{
			String sha = findFile(store, root, path, ref);
			if( sha == null ) return null;
			
			return content(store, root, "blob", sha);
		}

		/**
		 * Writes a Git object (blob, tree, commit, or tag) to the repository.
		 *
		 * @param store the storage backend
		 * @param root the root path of the bare Git repository
		 * @param type the Git object type ("blob", "tree", "commit", "tag")
		 * @param content the raw unwrapped content (not including header)
		 * @return the SHA-1 object ID (40-character hex string)
		 */
		public static String object(Storage.Type store, String root, String type, byte[] content)
		{
			synchronized(store)
			{
				if( type == null || !objectTypes.contains(type) )
					throw new IllegalArgumentException("Invalid object type: " + type);
				
				if( content == null ) content = new byte[0];
				
				try
				{
					MessageDigest sha = MessageDigest.getInstance("SHA-1");
					ByteArrayOutputStream zipped = new ByteArrayOutputStream();
					
					try( OutputStream zip = new DeflaterOutputStream(zipped) )
					{
						// Digest and compress header
						byte[] header = (type + " " + content.length + "\0").getBytes(StandardCharsets.UTF_8);
						sha.update(header);
						zip.write(header);
			
						// Digest and compress content
						sha.update(content);
						zip.write(content);
					}
					
					String shahex = sha2hex(sha.digest());
					String path = sha2path(root, shahex);
					
					if( store.containsEntry(path) )
					{
						// unlikely but can happen.
						// if the content is the same, fine.
						// else fail
						if( !Arrays.equals(zipped.toByteArray(), store.get(path)) )
							throw new IllegalStateException("Object hash clash");
					}
					else
						store.put(path, zipped.toByteArray());
					
					return shahex;
				}
				catch(Exception e)
				{
					throw new RuntimeException(e.getMessage(), e);
				}
			}
		}
		
		static String sha2path(String root, String sha)
		{
			String dir = sha.substring(0, 2);
			String file = sha.substring(2);
			String path = root + "/objects/" + dir + "/" + file;
			
			return path;
		}
		
		private static final char[] hexArray = "0123456789abcdef".toCharArray();
		static String sha2hex(byte[] sha) { return sha2hex(sha, 0); }
		static String sha2hex(byte[] sha, int offset)
		{
			if( sha.length - offset < 20 ) throw new IllegalArgumentException("Invalid raw SHA");
			char[] hexChars = new char[40];
			for( int i = 0; i < 20; i++ )
			{
				int v = sha[offset + i] & 0xFF;
				hexChars[i * 2] = hexArray[v >>> 4];
				hexChars[i * 2 + 1] = hexArray[v & 0x0F];
			}
			return new String(hexChars);
		}
		
		/**
		 * Creates a new branch pointing to the head.
		 *
		 * @param name the name of the new branch to create
		 */
		public static void createBranch(String name) { createBranch(store(), root(), name, null); }
		
		/**
		 * Creates a new branch pointing to the head.
		 *
		 * @param store the storage backend
		 * @param root the root path of the bare Git repository
		 * @param name the name of the new branch to create
		 */
		public static void createBranch(Storage.Type store, String root, String name) { createBranch(store, root, name, null); }
		
		/**
		 * Creates a new branch pointing to the latest commit of the specified reference,
		 * or to HEAD if no reference is provided.
		 *
		 * @param store the storage backend
		 * @param root the root path of the bare Git repository
		 * @param name the name of the new branch to create
		 * @param ref the source branch or tag name (null to use HEAD)
		 */
		public static void createBranch(Storage.Type store, String root, String name, String ref)
		{
			root = Storage.normalize(root);
			name = Storage.normalize(name);
			synchronized(store)
			{
				if( store.containsEntry(root + "/refs/heads/" + name) )
					throw new IllegalArgumentException("Duplicate branch name");
				if( store.containsEntry(root + "/refs/tags/" + name) )
					throw new IllegalArgumentException("Tag already exists with this name. Branch name must be unique.");
				
				String sha = latestCommit(store, root, ref);
				if( sha == null ) sha = "0000000000000000000000000000000000000000";
				store.put(root + "/refs/heads/" + name, sha);
			}
		}
		
		/**
		 * Creates a new tag pointing to the head.
		 *
		 * @param name the name of the new tag to create
		 */
		public static void createTag(String name) { createTag(store(), root(), name, null); }
		
		/**
		 * Creates a new tag pointing to the head.
		 *
		 * @param store the storage backend
		 * @param root the root path of the bare Git repository
		 * @param name the name of the new tag to create
		 */
		public static void createTag(Storage.Type store, String root, String name) { createTag(store, root, name, null); }
		
		/**
		 * Creates a new tag pointing to the latest commit of the specified reference,
		 * or to HEAD if no reference is provided.
		 *
		 * @param store the storage backend
		 * @param root the root path of the bare Git repository
		 * @param name the name of the new tag to create
		 * @param ref the source branch or tag name (null to use HEAD)
		 */
		public static void createTag(Storage.Type store, String root, String name, String ref)
		{
			root = Storage.normalize(root);
			name = Storage.normalize(name);
			synchronized(store)
			{
				if( store.containsEntry(root + "/refs/tags/" + name) )
					throw new IllegalArgumentException("Duplicate tag name");
				if( store.containsEntry(root + "/refs/heads/" + name) )
					throw new IllegalArgumentException("Branch already exists with this name. Tag name must be unique.");
				
				String sha = latestCommit(store, root, ref);
				if( sha == null ) throw new IllegalArgumentException("Nothing to tag. Commit something first.");
				store.put(root + "/refs/tags/" + name, sha);
			}
		}

		/**
		 * Renames a branch.
		 *
		 * @param oldName the current branch name
		 * @param newName the new branch name
		 */
		public static void renameBranch(String oldName, String newName) { renameBranch(store(), root(), oldName, newName); }

		/**
		 * Renames a branch.
		 *
		 * @param store the storage backend
		 * @param root the root path of the bare Git repository
		 * @param oldName the current branch name
		 * @param newName the new branch name
		 */
		public static void renameBranch(Storage.Type store, String root, String oldName, String newName)
		{
			synchronized(store)
			{
				createBranch(store, root, newName, oldName);
				removeBranch(store, root, oldName);
			}
		}

		/**
		 * Renames a tag.
		 *
		 * @param oldName the current tag name
		 * @param newName the new tag name
		 */
		public static void renameTag(String oldName, String newName) { renameTag(store(), root(), oldName, newName); }

		/**
		 * Renames a tag.
		 *
		 * @param store the storage backend
		 * @param root the root path of the bare Git repository
		 * @param oldName the current tag name
		 * @param newName the new tag name
		 */
		public static void renameTag(Storage.Type store, String root, String oldName, String newName)
		{
			synchronized(store)
			{
				createTag(store, root, newName, oldName);
				removeTag(store, root, oldName);
			}
		}
		
		/**
		 * Removes a branch.
		 * 
		 * @param name the branch name
		 */
		public static void removeBranch(String name) { removeBranch(store(), root(), name); }
		
		/**
		 * Removes a branch.
		 * 
		 * @param store the storage backend
		 * @param root the root path of the bare Git repository
		 * @param name the branch name
		 */
		public static void removeBranch(Storage.Type store, String root, String name)
		{
			root = Storage.normalize(root);
			name = Storage.normalize(name);
			synchronized(store)
			{
				store.remove(root + "/refs/heads/" + name);
			}
		}

		/**
		 * Removes a tag.
		 * 
		 * @param name the tag name
		 */
		public static void removeTag(String name) { removeTag(store(), root(), name); }

		/**
		 * Removes a tag.
		 * 
		 * @param store the storage backend
		 * @param root the root path of the bare Git repository
		 * @param name the tag name
		 */
		public static void removeTag(Storage.Type store, String root, String name)
		{
			root = Storage.normalize(root);
			name = Storage.normalize(name);
			synchronized(store)
			{
				store.remove(root + "/refs/tags/" + name);
			}
		}
		
		/**
		 * Creates a new commit in the specified branch (or HEAD) for the specified file.
		 * 
		 * @param path the file path
		 * @param content the file content
		 * @param branch the target branch (null or empty implies HEAD)
		 */
		public static void createFile(String path, byte[] content) { createFile(store(), root(), path, content, "System", "Auto commit", null); }
		
		/**
		 * Creates a new commit in the specified branch (or HEAD) for the specified file.
		 * 
		 * @param path the file path
		 * @param content the file content
		 * @param author the author attributions
		 * @param message the commit message
		 * @param branch the target branch (null or empty implies HEAD)
		 */
		public static void createFile(String path, byte[] content, String author, String message) { createFile(store(), root(), path, content, author, message, null); }

		/**
		 * Creates a new commit in the specified branch (or HEAD) for the specified file.
		 * If the file already exists, its content is updated, else it is created.
		 * 
		 * @param store the storage backend
		 * @param root the root path of the bare Git repository
		 * @param path the file path
		 * @param content the file content
		 * @param author the author attributions
		 * @param message the commit message
		 * @param branch the target branch (null or empty implies HEAD)
		 */
		public static void createFile(Storage.Type store, String root, String path, byte[] content, String author, String message, String branch)
		{
			synchronized(store)
			{
				path = Storage.normalize(path);
				String latestTreeSha = latestTree(store, root, branch);
				
				// Create the object for the file itself
				String newBlobSha = object(store, root, "blob", content);
				
				// Rebuild the tree including the file
				LinkedList<String> paths = new LinkedList<>();
				for( String s : StringUtils.split(path, "/") ) paths.add(s);
				String newTreeSha = rebuildTreeInsert(store, root, latestTreeSha, newBlobSha, paths);
				
				// Save the commit
				commit(store, root, newTreeSha, author, message, branch);
			}
		}
		
		/**
		 * Creates a new commit with the specified tree for the specified branch (or HEAD).
		 * 
		 * @param store the storage backend
		 * @param root the root path of the bare Git repository
		 * @param treeSha the new tree sha
		 * @param author the author attributions
		 * @param message the commit message
		 * @param branch the target branch (null or empty implies HEAD)
		 */
		public static void commit(Storage.Type store, String root, String treeSha, String author, String message, String branch)
		{
			root = Storage.normalize(root);
			branch = Storage.normalize(branch);
			synchronized(store)
			{
				String latestCommitSha = latestCommit(store, root, branch);
				
				// Build commit with the new tree
				StringBuilder commit = new StringBuilder();
				commit.append("tree ").append(treeSha).append("\n");
				if( latestCommitSha != null )
					commit.append("parent ").append(latestCommitSha).append("\n");
	
				String timestamp = Long.toString(System.currentTimeMillis() / 1000L);
				String timezone = "+0000";
				if( message == null || message.isBlank() ) message = "autocommit";
	
				commit.append("author ").append(author).append(" ").append(timestamp).append(" ").append(timezone).append("\n");
				commit.append("committer ").append(author).append(" ").append(timestamp).append(" ").append(timezone).append("\n");
				commit.append("\n");
				commit.append(message).append("\n");
	
				String commitSha = object(store, root, "commit", commit.toString().getBytes(StandardCharsets.UTF_8));
	
				// Update branch ref
				if( branch == null || branch.isBlank() )
				{
					String head = store.getString(root + "/HEAD");
					if( head == null || !head.startsWith("ref: "))
						throw new IllegalStateException("HEAD is not a symbolic ref: " + head);
					branch = head.split("/")[2];
				}
				
				store.put(root + "/refs/heads/" + branch, commitSha);
			}
		}
		
		/**
		 * Checks if a commit SHA is an ancestor (down the history) of the provided commit SHA.
		 * This can be used to check the validity of the chain.
		 * 
		 * @param store the storage backend
		 * @param root the root path of the bare Git repository
		 * @param ancestor the old SHA
		 * @param descendant the new SHA
		 * @returns true if the chain is complete
		 */
		static boolean isAncestor(Storage.Type store, String root, String ancestor, String descendant) { return isAncestor(store, root, ancestor, descendant, Collections.emptyList()); }
		
		/**
		 * Checks if a commit SHA is an ancestor (down the history) of the provided commit SHA.
		 * This can be used to check the validity of the chain.
		 * 
		 * @param store the storage backend
		 * @param root the root path of the bare Git repository
		 * @param ancestor the old SHA
		 * @param descendant the new SHA
		 * @param objects the list of temporary objects (not written) to include in the ancestor lookup
		 * @returns true if the chain is complete
		 */
		static boolean isAncestor(Storage.Type store, String root, String ancestor, String descendant, List<Tuple<String, byte[]>> objects)
		{
			Deque<String> queue = new ArrayDeque<>();
			Set<String> visited = new HashSet<>();
			queue.add(descendant);

			while( !queue.isEmpty() )
			{
				String sha = queue.poll();
				if( !visited.add(sha) ) continue;
				if( sha.equals(ancestor) ) return true;

				Tuple<String, byte[]> obj = object(store, root, sha);
				
				// if not present, then lookup in local objects
				if( obj == null )
				{
					try
					{
						MessageDigest sha1 = MessageDigest.getInstance("SHA-1");
						for( Tuple<String, byte[]> object : objects )
						{
							if( !"commit".equals(object.a) ) continue;
							sha1.update((object.a + " " + object.b.length + "\0").getBytes());
							sha1.update(object.b);
							if( sha.equals(sha2hex(sha1.digest())) )
							{
								obj = object;
								break;
							}
						}
					}
					catch(Exception e)
					{
						throw new RuntimeException("Hash computation failed", e);
					}
				}
				
				if( obj == null || !"commit".equals(obj.a) ) continue;

				String text = new String(obj.b, StandardCharsets.UTF_8);
				for( String line : StringUtils.split(text, "\n") )
				{
					if( line.startsWith("parent ") )
						queue.add(line.substring(7).trim());
				}
			}

			return false;
		}
		
		/**
		 * Rebuilds the tree files for the affected parts of the path to insert a new object blob
		 * 
		 * @param store the storage backend
		 * @param root the root path of the bare Git repository
		 * @param treeSha the current tree sha
		 * @param blobSha the modified file blob
		 * @param parts the path parts to the file
		 * @return the new tree sha
		 */
		private static String rebuildTreeInsert(Storage.Type store, String root, String treeSha, String newBlobSha, LinkedList<String> parts)
		{
			String name = parts.removeFirst();
			List<Triple<String, String, String>> entries = (treeSha == null ? new ArrayList<>() : decodeTree(content(store, root, "tree", treeSha)));
			
			if( parts.isEmpty() )
			{
				// this is the file itself
				boolean found = false;
				for( Triple<String, String, String> entry : entries )
				{
					if( entry.b.equals(name) )
					{
						entry.c = newBlobSha;
						found = true;
						break;
					}
				}
				if( !found )
					entries.add(Triple.of("100644", name, newBlobSha));
			}
			else
			{
				// this is an intermediate directory
				boolean found = false;
				for( Triple<String, String, String> entry : entries )
				{
					if( entry.b.equals(name) && entry.a.equals("040000") )
					{
						entry.c = rebuildTreeInsert(store, root, entry.c, newBlobSha, parts);
						found = true;
						break;
					}
				}
				if( !found )
				{
					String subtreeSha = rebuildTreeInsert(store, root, null, newBlobSha, parts);
					entries.add(Triple.of("040000", name, subtreeSha));
				}
			}
			
			return object(store, root, "tree", encodeTree(entries));
		}
		
		/**
		 * Rebuilds the tree files for the affected parts of the path to remove an object blob.
		 * Empty directories are also removed recursively.
		 * 
		 * @param store the storage backend
		 * @param root the root path of the bare Git repository
		 * @param treeSha the current tree sha
		 * @param parts the path parts to the file
		 * @return the new tree sha
		 */
		/*private static String rebuildTreeRemove(Storage.Type store, String root, String treeSha, LinkedList<String> parts)
		{
			String name = parts.removeFirst();
			List<Triple<String, String, String>> entries = (treeSha == null ? new ArrayList<>() : decodeTree(content(store, root, "tree", treeSha)));
			
			if( parts.isEmpty() )
			{
				// this is the file itself
				for( int i = 0; i < entries.size(); i++ )
				{
					Triple<String, String, String> entry = entries.get(i);
					if( entry.b.equals(name) )
					{
						entries.remove(i);
						break;
					}
				}
			}
			else
			{
				// this is an intermediate directory
				for( int i = 0; i < entries.size(); i++ )
				{
					Triple<String, String, String> entry = entries.get(i);
					if( entry.b.equals(name) && entry.a.equals("040000") )
					{
						String newSubtreeSha = rebuildTreeRemove(store, root, entry.c, parts);
						if (newSubtreeSha == null)
						{
							entries.remove(i);
						}
						else
						{
							entries.set(i, Triple.of("040000", name, newSubtreeSha));
						}
						break;
					}
				}
			}
			
			return entries.isEmpty() ? null : object(store, root, "tree", encodeTree(entries));
		}*/
		
		/**
		 * Decodes the content of the binary tree format
		 * 
		 * @param data the tree binary content (inflated, without header)
		 * @return the list of entries in the tree. Each triple is the mode, name and sha.
		 */
		private static List<Triple<String, String, String>> decodeTree(byte[] data)
		{
			LinkedList<Triple<String, String, String>> entries = new LinkedList<>();
			
			int i = 0, mark = 0;
			while( i < data.length )
			{
				// =========== PARSE FILE MODE
				mark = i;
				while( data[i] != ' ' ) i++;
				String mode = new String(data, mark, i - mark, StandardCharsets.US_ASCII);
				if( !mode.equals("100644") && !mode.equals("100755") && !mode.equals("040000") && !mode.equals("40000") )
					throw new IllegalArgumentException("Illegal tree object mode: " + mode);
				i++; // skip space
				if( mode.equals("40000") ) mode = "040000"; // some clients omit the leading zero
				
				// =========== PARSE FILE NAME
				mark = i;
				while( data[i] != 0 ) i++;
				String name = new String(data, mark, i - mark, StandardCharsets.ISO_8859_1);
				i++; // skip \0
				
				// =========== PARSE FILE SHA
				if( i + 20 > data.length) throw new IllegalArgumentException("Corrupted tree object");
				String sha = sha2hex(data, i);
				i += 20;
				
				entries.add(Triple.of(mode, name, sha));
			}
			
			return entries;
		}
		
		/**
		 * Encodes entries into binary tree format
		 * 
		 * @param entries the tree entries
		 * @return the binary tree content (inflated, without header)
		 */
		private static byte[] encodeTree(List<Triple<String, String, String>> entries)
		{
			entries.sort(Comparator.comparing(e -> e.b));
			
			ByteArrayOutputStream data = new ByteArrayOutputStream();
			try
			{
				for (Triple<String, String, String> entry : entries)
				{
					data.write((entry.a + " " + entry.b).getBytes(StandardCharsets.UTF_8));
					data.write(0);
					for (int i = 0; i < 40; i += 2)
						data.write(Integer.parseInt(entry.c.substring(i, i + 2), 16));
				}
			}
			catch(Exception e) { throw new RuntimeException(e); }
			
			return data.toByteArray();
		}
		
		/**
		 * Removes a file or folder from the specified branch (or HEAD) and creates a new commit reflecting the deletion.
		 * If the path or its parent directories do not exist, this is a no-op (no commit is made).
		 *
		 * @param path the file or folder path to remove
		 */
		public static void remove(String path) { remove(store(), root(), path, "System", "Auto commit", null); }
		
		/**
		 * Removes a file or folder from the specified branch (or HEAD) and creates a new commit reflecting the deletion.
		 * If the path or its parent directories do not exist, this is a no-op (no commit is made).
		 *
		 * @param store the storage backend
		 * @param path the file or folder path to remove
		 * @param author the author attributions
		 * @param message the commit message
		 */
		public static void remove(String path, String author, String message) { remove(store(), root(), path, author, message, null); }

		/**
		 * Removes a file from the specified branch (or HEAD) and creates a new commit reflecting the deletion.
		 * If the file or its parent directories do not exist, this is a no-op (no commit is made).
		 *
		 * @param store the storage backend
		 * @param root the root path of the bare Git repository
		 * @param path the file path to remove
		 * @param author the author attributions
		 * @param message the commit message
		 * @param branch the target branch (null or empty implies HEAD)
		 */
		/*public static void removeFile(Storage.Type store, String root, String path, String author, String message, String branch)
		{
			synchronized (store)
			{
				path = Storage.normalize(path);
				if( !list(store, root, branch).contains("/" + path) ) return; // path not in the tree
				
				String latestTreeSha = latestTree(store, root, branch);
				if( latestTreeSha == null ) return; // nothing to delete
	
				LinkedList<String> parts = new LinkedList<>();
				for( String s : StringUtils.split(path, "/") ) parts.add(s);
	
				String newTreeSha = rebuildTreeRemove(store, root, latestTreeSha, parts);
				if( newTreeSha == null )
				{
					// repo would be empty — create empty tree
					newTreeSha = object(store, root, "tree", new byte[0]);
				}
	
				// Only commit if the file actually existed and something changed
				if( !newTreeSha.equals(latestTreeSha) )
					commit(store, root, newTreeSha, author, message, branch);
			}
		}*/
		
		/**
		 * Removes a file or folder from the specified branch (or HEAD) and creates a new commit reflecting the deletion.
		 * If the path or its parent directories do not exist, this is a no-op (no commit is made).
		 *
		 * @param store   the storage backend
		 * @param root    the root path of the bare Git repository
		 * @param path    the file or folder path to remove
		 * @param author  the author attributions
		 * @param message the commit message
		 * @param branch  the target branch (null or empty implies HEAD)
		 */
		public static void remove(Storage.Type store, String root, String path, String author, String message, String branch)
		{
			synchronized (store)
			{
				path = Storage.normalize(path);
				if( path == null || path.isBlank() ) return;

				String latestTreeSha = latestTree(store, root, branch);
				if( latestTreeSha == null ) return; // branch not found -> no-op

				// Split path
				LinkedList<String> parts = new LinkedList<>();
				for( String s : StringUtils.split(path, "/") ) parts.add(s);
				if( parts.isEmpty() ) return;

				// Walk from root to parent of target, collecting spine entries
				// Each item: Tuple<dirNameOrNullAtRoot, entries>
				LinkedList<Tuple<String, List<Triple<String, String, String>>>> spine = new LinkedList<>();
				spine.add(Tuple.of(null, decodeTree(object(store, root, latestTreeSha).b))); // root entries

				for( int d = 0; d < parts.size() - 1; d++ )
				{
					String seg = parts.get(d);
					List<Triple<String, String, String>> parentEntries = spine.getLast().b;
					Triple<String, String, String> dir = ListUtils.find(parentEntries, e -> e.a.endsWith("40000") && e.b.equals(seg));
					if( dir == null )
					{
						// parent directory in the path does not exist -> no-op
						return;
					}
					spine.add(Tuple.of(seg, decodeTree(object(store, root, dir.c).b)));
				}

				// Target leaf name and parent entries (root if depth == 1)
				String leaf = parts.getLast();
				List<Triple<String, String, String>> parentEntries = spine.getLast().b;

				// Find target entry (file or dir) in parent
				int leafPos = -1;
				for( int i = 0; i < parentEntries.size(); i++ )
				{
					if( parentEntries.get(i).b.equals(leaf) ) { leafPos = i; break; }
				}
				if( leafPos < 0 ) return; // target not present -> no-op

				// Remove the leaf entry
				parentEntries.remove(leafPos);

				// Special case: parent is root and we just edited it directly
				if( spine.size() == 1 )
				{
					parentEntries.sort(Comparator.comparing(e -> e.b));                 // write root even if empty
					String newRootTreeSha = object(store, root, "tree", encodeTree(parentEntries));
					commit(store, root, newRootTreeSha, author, message, branch);
					return;
				}

				// Otherwise, bubble up with pruning
				boolean prune = parentEntries.isEmpty(); // if empty, remove this directory from its parent too (except root)
				String childSha = null;

				// If not empty, write the updated parent tree now
				if( !prune )
				{
					parentEntries.sort(Comparator.comparing(e -> e.b));
					childSha = object(store, root, "tree", encodeTree(parentEntries));
				}

				// Walk ancestors from parent-of-leaf up to ROOT (level 0)
				for( int level = spine.size() - 2; level >= 0; level-- )
				{
					List<Triple<String, String, String>> entries = new ArrayList<>(spine.get(level).b);
					String childName = spine.get(level + 1).a; // the name of the directory at the next level down (never null here)

					// Locate that child in this ancestor
					int idx = -1;
					for( int i = 0; i < entries.size(); i++ )
					{
						Triple<String, String, String> e = entries.get(i);
						if( e.a.endsWith("40000") && e.b.equals(childName) ) { idx = i; break; }
					}
					if( idx < 0 ) return; // path broken above -> abort without commit (no writes have been persisted except trees without a commit)

					if( prune )
					{
						// Remove now-empty child directory
						entries.remove(idx);

						if( entries.isEmpty() )
						{
							if( level == 0 )
							{
								// ROOT: cannot prune away the root; write empty root tree
								entries.sort(Comparator.comparing(e -> e.b));
								childSha = object(store, root, "tree", encodeTree(entries));
								prune = false; // stop pruning
							}
							else
							{
								// keep pruning upward; no tree write at this level
								childSha = null;
								prune = true;
							}
						}
						else
						{
							entries.sort(Comparator.comparing(e -> e.b));
							childSha = object(store, root, "tree", encodeTree(entries));
							prune = false; // pruning stops here
						}
					}
					else
					{
						// Replace child's SHA with the updated subtree SHA
						Triple<String, String, String> e = entries.get(idx);
						entries.set(idx, Triple.of(e.a, e.b, childSha));
						entries.sort(Comparator.comparing(e2 -> e2.b));
						childSha = object(store, root, "tree", encodeTree(entries));
					}
				}

				String newRootTreeSha = childSha; // set by the loop; guaranteed non-null because root is always written
				commit(store, root, newRootTreeSha, author, message, branch);
			}
		}

		
		/**
		 * Renames an existing folder within the HEAD, creating a new commit reflecting the move.
		 * 
		 * @param oldPath the current folder path
		 * @param newPath the new folder path
		 */
		//public static void renameFolder(String oldPath, String newPath) { renameFolder(store(), root(), oldPath, newPath, "System", "Auto commit", null); }
		
		/**
		 * Renames an existing folder within the HEAD, creating a new commit reflecting the move.
		 * 
		 * @param oldPath the current folder path
		 * @param newPath the new folder path
		 * @param author the author attributions
		 * @param message the commit message
		 */
		//public static void renameFolder(String oldPath, String newPath, String author, String message) { renameFolder(store(), root(), oldPath, newPath, author, message, null); }
		
		/**
		 * Renames an existing folder within the HEAD, creating a new commit reflecting the move.
		 * 
		 * @param store the storage backend
		 * @param oldPath the current folder path
		 * @param newPath the new folder path
		 */
		//public static void renameFolder(Storage.Type store, String oldPath, String newPath) { renameFolder(store, "", oldPath, newPath, "System", "Auto commit", null); }
		
		/**
		 * Renames an existing folder within the HEAD, creating a new commit reflecting the move.
		 * 
		 * @param store the storage backend
		 * @param oldPath the current folder path
		 * @param newPath the new folder path
		 * @param author the author attributions
		 * @param message the commit message
		 */
		//public static void renameFolder(Storage.Type store, String oldPath, String newPath, String author, String message) { renameFolder(store, "", oldPath, newPath, author, message, null); }
		
		/**
		 * Renames an existing folder within the same branch, creating a new commit reflecting the move.
		 * 
		 * @param store the storage backend
		 * @param oldPath the current folder path
		 * @param newPath the new folder path
		 * @param author the author attributions
		 * @param message the commit message
		 * @param branch the target branch (null or empty implies HEAD)
		 */
		//public static void renameFolder(Storage.Type store, String oldPath, String newPath, String author, String message, String branch) { renameFolder(store, "", oldPath, newPath, author, message, branch); }
		
		/**
		 * Renames an existing folder within the same branch, creating a new commit reflecting the move.
		 *
		 * @param store the storage backend
		 * @param root the root path of the bare Git repository
		 * @param oldPath the current folder path
		 * @param newPath the new folder path
		 * @param author the author attributions
		 * @param message the commit message
		 * @param branch the target branch (null or empty implies HEAD)
		 */
		/*public static void renameFolder(Storage.Type store, String root, String oldPath, String newPath, String author, String message, String branch)
		{
			synchronized (store)
			{
				oldPath = Storage.normalize(oldPath);
				newPath = Storage.normalize(newPath);
				if( Objects.equals(oldPath, newPath) ) return; // identical path

				// prevent moving inside itself
				if( newPath.startsWith(oldPath.endsWith("/") ? oldPath : oldPath + "/") )
					throw new IllegalArgumentException("Destination is inside the source folder");

				String latestTreeSha = latestTree(store, root, branch);
				if( latestTreeSha == null ) throw new IllegalArgumentException("Branch not found");

				// Existence checks: source must exist as a directory; destination must not exist (dir or file)
				Triple<String, String, String> srcEntry = findEntry(store, root, oldPath, branch);
				if( srcEntry == null || !srcEntry.a.endsWith("40000") )
					throw new IllegalArgumentException("Source does not exist or is not a directory");
				if( findEntry(store, root, newPath, branch) != null )
					throw new IllegalArgumentException("Destination already exists");

				// Split paths
				LinkedList<String> oldParts = new LinkedList<>();
				for( String s : StringUtils.split(oldPath, "/") ) oldParts.add(s);
				LinkedList<String> newParts = new LinkedList<>();
				for( String s : StringUtils.split(newPath, "/") ) newParts.add(s);
				if( oldParts.isEmpty() || newParts.isEmpty() ) throw new IllegalArgumentException("Invalid paths");

				// Compute longest common prefix
				int longestCommonPrefix = 0;
				while( longestCommonPrefix < oldParts.size() && longestCommonPrefix < newParts.size()
						&& Objects.equals(oldParts.get(longestCommonPrefix), newParts.get(longestCommonPrefix)) )
					longestCommonPrefix++;

				// Build the COMMON spine entries from root down to LCA (inclusive).
				// Each item is Tuple<dirNameOrNullAtRoot, entriesOfThatTree>
				LinkedList<Tuple<String, List<Triple<String, String, String>>>> common = new LinkedList<>();
				common.add(Tuple.of(null, decodeTree(object(store, latestTreeSha).b))); // root entries (root has no name)

				String walkSha = latestTreeSha;
				for( int d = 0; d < longestCommonPrefix; d++ )
				{
					String name = oldParts.get(d); // same as newParts.get(d)
					Triple<String, String, String> dir = ListUtils.find(common.getLast().b, e -> e.a.endsWith("40000") && e.b.equals(name));
					if( dir == null ) throw new IllegalStateException("Broken common spine at: " + name);
					walkSha = dir.c;
					common.add(Tuple.of(name, decodeTree(object(store, walkSha).b)));
				}
				// LCA entries = common.getLast().b

				// Build REMOVE chain: from old parent down to the leaf directory to be removed from its parent.
				// We need to mutate the parent of the leaf first, so include parents starting at depth longestCommonPrefix up to oldParts.size()-2.
				LinkedList<Tuple<String, List<Triple<String, String, String>>>> remove = new LinkedList<>();
				if( oldParts.size() - 1 >= longestCommonPrefix )
				{
					// start from the LCA tree entries
					List<Triple<String, String, String>> curEntries = common.getLast().b;
					for( int d = longestCommonPrefix; d <= oldParts.size() - 2; d++ )
					{
						String seg = oldParts.get(d);
						Triple<String, String, String> dir = ListUtils.find(curEntries, e -> e.a.endsWith("40000") && e.b.equals(seg));
						if( dir == null ) throw new IllegalStateException("Old branch missing at: " + seg);
						List<Triple<String, String, String>> childEntries = decodeTree(object(store, dir.c).b);
						remove.add(Tuple.of(seg, childEntries));
						curEntries = childEntries;
					}
				}
				// The leaf directory name (the one to be reattached) is:
				String oldLeafName = oldParts.getLast();
				String newLeafName = newParts.getLast();
				String movedSubtreeSha = srcEntry.c; // preserve subtree SHA as-is

				// Build ADD chain: from LCA down to new parent. Create missing parents if needed.
				LinkedList<Tuple<String, List<Triple<String, String, String>>>> add = new LinkedList<>();
				{
					// start from the LCA entries and walk to new parent (exclusive of the leaf)
					List<Triple<String, String, String>> curEntries = common.getLast().b;
					for( int d = longestCommonPrefix; d <= newParts.size() - 2; d++ )
					{
						String seg = newParts.get(d);
						Triple<String, String, String> dir = ListUtils.find(curEntries, e -> e.a.endsWith("40000") && e.b.equals(seg));
						if( dir == null )
						{
							// create missing parent: add empty tree entry now, write later when bubbling up
							List<Triple<String, String, String>> emptyEntries = new ArrayList<>();
							add.add(Tuple.of(seg, emptyEntries));
							// Add a synthetic directory entry in curEntries so subsequent lookups can proceed
							curEntries.add(Triple.of("040000", seg, "<pending>")); // placeholder sha; will be replaced during bubble-up
						}
						else
						{
							List<Triple<String, String, String>> childEntries = decodeTree(object(store, dir.c).b);
							add.add(Tuple.of(seg, childEntries));
							curEntries = childEntries;
						}
					}
				}

				// We will produce new SHAs bottom-up, tracking child SHA for each step.
				String updatedOldBranchChildSha = null; // the SHA to place under the first segment below LCA on the old branch (may be null if pruned entirely)
				String updatedNewBranchChildSha = null; // the SHA to place under the first segment below LCA on the new branch

				// 1) Handle same-parent rename fast path: both paths share all parents except the last segment
				boolean sameParent = (oldParts.size() == newParts.size() && longestCommonPrefix == oldParts.size() - 1);
				if( sameParent )
				{
					// Parent entries are under: if no parents at all, parent is root (LCA is root)
					List<Triple<String, String, String>> parentEntries = common.getLast().b;
					// Remove old entry (directory)
					int oldPos = -1;
					for( int i = 0; i < parentEntries.size(); i++ )
					{
						Triple<String, String, String> e = parentEntries.get(i);
						if( e.b.equals(oldLeafName) ) { oldPos = i; break; }
					}
					if( oldPos < 0 ) throw new IllegalStateException("Old entry vanished in parent");
					parentEntries.remove(oldPos);

					// Ensure no collision with destination name
					if( ListUtils.find(parentEntries, e -> e.b.equals(newLeafName)) != null )
						throw new IllegalArgumentException("Destination already exists");

					// Insert the same subtree SHA under the new name
					parentEntries.add(Triple.of("040000", newLeafName, movedSubtreeSha));
					parentEntries.sort(Comparator.comparing(e -> e.b));

					// Write updated parent tree
					String parentSha = object(store, "tree", encodeTree(parentEntries));

					// Bubble up through COMMON spine to root
					String childSha = parentSha;
					for( int up = common.size() - 2; up >= 0; up-- ) // start at parent of this parent, up to root
					{
						List<Triple<String, String, String>> entries = new ArrayList<>(common.get(up).b);
						String childName = common.get(up + 1).a; // the name of the child dir at the next level
						if( childName != null )
						{
							for( int i = 0; i < entries.size(); i++ )
							{
								Triple<String, String, String> e = entries.get(i);
								if( e.a.endsWith("40000") && e.b.equals(childName) )
								{
									entries.set(i, Triple.of(e.a, e.b, childSha));
									break;
								}
							}
						}
						entries.sort(Comparator.comparing(e -> e.b));
						childSha = object(store, "tree", encodeTree(entries));
					}
					String newRootTreeSha = childSha;
					commit(store, root, newRootTreeSha, author, message, branch);
					return;
				}

				// 2) General case: different parents. First remove old leaf from its parent, pruning empty dirs upwards until LCA.
				{
					// parent entries of the leaf are either the last of `remove` if it exists, else LCA entries
					List<Triple<String, String, String>> curEntries = remove.isEmpty() ? common.getLast().b : remove.getLast().b;

					// Remove the old leaf dir from its parent
					int pos = -1;
					for( int i = 0; i < curEntries.size(); i++ )
					{
						Triple<String, String, String> e = curEntries.get(i);
						if( e.a.endsWith("40000") && e.b.equals(oldLeafName) ) { pos = i; break; }
					}
					if( pos < 0 ) throw new IllegalStateException("Old directory not found in its parent");
					curEntries.remove(pos);

					// If parent becomes empty, mark for pruning; else write it to get its new SHA and bubble the SHA up the old branch towards LCA
					boolean prune = curEntries.isEmpty();
					String childSha = null;
					if( !prune )
					{
						curEntries.sort(Comparator.comparing(e -> e.b));
						childSha = object(store, "tree", encodeTree(curEntries));
					}

					// Bubble towards LCA using the remove chain (from parent-of-leaf up to just below LCA)
					for( int i = remove.size() - 1; i >= 0; i-- )
					{
						String dirName = remove.get(i).a;
						List<Triple<String, String, String>> parentEntries;
						if( i == 0 ) parentEntries = new ArrayList<>(common.getLast().b); // next step is LCA
						else parentEntries = new ArrayList<>(remove.get(i - 1).b);

						// Find entry "dirName" in parentEntries
						int idx = -1;
						for( int k = 0; k < parentEntries.size(); k++ )
						{
							Triple<String, String, String> e = parentEntries.get(k);
							if( e.a.endsWith("40000") && e.b.equals(dirName) ) { idx = k; break; }
						}
						if( idx < 0 ) throw new IllegalStateException("Ancestor dir missing on old branch: " + dirName);

						if( prune )
						{
							// remove this empty dir from its parent
							parentEntries.remove(idx);
							if( parentEntries.isEmpty() )
							{
								// keep pruning upwards
								prune = true;
								childSha = null;
							}
							else
							{
								parentEntries.sort(Comparator.comparing(e -> e.b));
								childSha = object(store, "tree", encodeTree(parentEntries));
								prune = false; // pruning stops, we now have a new subtree sha to attach higher up
							}
						}
						else
						{
							// replace this child's sha with the updated sha from below
							Triple<String, String, String> e = parentEntries.get(idx);
							parentEntries.set(idx, Triple.of(e.a, e.b, childSha));
							parentEntries.sort(Comparator.comparing(e2 -> e2.b));
							childSha = object(store, "tree", encodeTree(parentEntries));
						}
					}
					// After finishing this loop, childSha is the updated SHA for the first segment under LCA on the old branch,
					// or null when the entire old branch segment was pruned from LCA.
					updatedOldBranchChildSha = childSha; // may be null if pruned
				}

				// 3) Build destination branch: ensure new parent chain exists, then insert leaf under new name, bubble up to LCA.
				{
					// Start from LCA entries
					List<Triple<String, String, String>> parentEntriesAtLevel = common.getLast().b;

					// Walk down to new parent while creating missing dirs as needed in 'add'
					// We will store for each newly written child the SHA to bubble up.
					String childSha = null;

					// Descend segments longestCommonPrefix .. newParts.size()-2
					for( int i = 0; i <= add.size() - 1; i++ )
					{
						String seg = add.get(i).a;
						List<Triple<String, String, String>> entriesHere = add.get(i).b;

						// Check if this dir already exists in parentEntriesAtLevel
						int pos = -1;
						Triple<String, String, String> existing = null;
						for( int k = 0; k < parentEntriesAtLevel.size(); k++ )
						{
							Triple<String, String, String> e = parentEntriesAtLevel.get(k);
							if( e.a.endsWith("40000") && e.b.equals(seg) ) { pos = k; existing = e; break; }
						}
						if( pos < 0 )
						{
							// create a new empty dir; we already have entriesHere initialized empty
							// write the empty dir to get its sha
							String newDirSha = object(store, "tree", encodeTree(entriesHere));
							parentEntriesAtLevel.add(Triple.of("040000", seg, newDirSha));
							parentEntriesAtLevel.sort(Comparator.comparing(e -> e.b));
							// write parent with this new child to get parent's sha for the next upper level bubble later
							String newParentSha = object(store, "tree", encodeTree(parentEntriesAtLevel));
							// move down into the newly created dir
							parentEntriesAtLevel = entriesHere;
							childSha = newParentSha; // keep last written parent sha for completeness, though not used until bubbling
						}
						else
						{
							// descend into existing directory
							parentEntriesAtLevel = entriesHere;
						}
					}

					// Now we are at the new parent entries list (if there were no parents to add, this is LCA entries).
					// Ensure no collision at destination leaf name with either blob or tree.
					if( ListUtils.find(parentEntriesAtLevel, e -> e.b.equals(newLeafName)) != null )
						throw new IllegalArgumentException("Destination already exists");

					// Insert the moved subtree under new name
					parentEntriesAtLevel.add(Triple.of("040000", newLeafName, movedSubtreeSha));
					parentEntriesAtLevel.sort(Comparator.comparing(e -> e.b));
					childSha = object(store, "tree", encodeTree(parentEntriesAtLevel));

					// Bubble up the new child sha through the ADD chain back to LCA
					for( int i = add.size() - 1; i >= 0; i-- )
					{
						String dirName = add.get(i).a;
						// parent entries one level above:
						List<Triple<String, String, String>> parentEntries;
						if( i == 0 ) parentEntries = new ArrayList<>(common.getLast().b); // LCA
						else parentEntries = new ArrayList<>(add.get(i - 1).b);

						int idx = -1;
						for( int k = 0; k < parentEntries.size(); k++ )
						{
							Triple<String, String, String> e = parentEntries.get(k);
							if( e.a.endsWith("40000") && e.b.equals(dirName) ) { idx = k; break; }
						}
						if( idx < 0 )
						{
							// if this parent was created earlier in this method but not visible here yet, add it
							parentEntries.add(Triple.of("040000", dirName, childSha));
						}
						else
						{
							Triple<String, String, String> e = parentEntries.get(idx);
							parentEntries.set(idx, Triple.of(e.a, e.b, childSha));
						}
						parentEntries.sort(Comparator.comparing(e -> e.b));
						childSha = object(store, "tree", encodeTree(parentEntries));
					}
					updatedNewBranchChildSha = childSha; // this is the SHA to hook under the first differing segment at LCA
				}

				// 4) Stitch at LCA and bubble to root through COMMON
				{
					List<Triple<String, String, String>> lcaEntries = new ArrayList<>(common.getLast().b);

					// Replace or delete the old child under LCA
					if( longestCommonPrefix < oldParts.size() )
					{
						String oldChildName = oldParts.get(longestCommonPrefix);
						int idx = -1;
						for( int i = 0; i < lcaEntries.size(); i++ )
						{
							Triple<String, String, String> e = lcaEntries.get(i);
							if( e.a.endsWith("40000") && e.b.equals(oldChildName) ) { idx = i; break; }
						}
						if( idx >= 0 )
						{
							if( updatedOldBranchChildSha == null )
							{
								// entire old branch pruned away
								lcaEntries.remove(idx);
							}
							else
							{
								Triple<String, String, String> e = lcaEntries.get(idx);
								lcaEntries.set(idx, Triple.of(e.a, e.b, updatedOldBranchChildSha));
							}
						}
					}

					// Add or replace the new child under LCA
					if( longestCommonPrefix < newParts.size() )
					{
						String newChildName = newParts.get(longestCommonPrefix);
						int idx = -1;
						for( int i = 0; i < lcaEntries.size(); i++ )
						{
							Triple<String, String, String> e = lcaEntries.get(i);
							if( e.a.endsWith("40000") && e.b.equals(newChildName) ) { idx = i; break; }
						}
						if( idx < 0 )
							lcaEntries.add(Triple.of("040000", newChildName, updatedNewBranchChildSha));
						else
						{
							Triple<String, String, String> e = lcaEntries.get(idx);
							lcaEntries.set(idx, Triple.of(e.a, e.b, updatedNewBranchChildSha));
						}
					}

					lcaEntries.sort(Comparator.comparing(e -> e.b));
					String childSha = object(store, "tree", encodeTree(lcaEntries));

					// Bubble up through COMMON spine to root
					for( int up = common.size() - 2; up >= 0; up-- )
					{
						List<Triple<String, String, String>> entries = new ArrayList<>(common.get(up).b);
						String childName = common.get(up + 1).a; // name of the child dir at next level
						if( childName != null )
						{
							for( int i = 0; i < entries.size(); i++ )
							{
								Triple<String, String, String> e = entries.get(i);
								if( e.a.endsWith("40000") && e.b.equals(childName) )
								{
									entries.set(i, Triple.of(e.a, e.b, childSha));
									break;
								}
							}
						}
						entries.sort(Comparator.comparing(e -> e.b));
						childSha = object(store, "tree", encodeTree(entries));
					}
					String newRootTreeSha = childSha;
					commit(store, root, newRootTreeSha, author, message, branch);
				}
			}
		}*/
		
		/**
		 * Renames (moves) an existing file or folder within the same branch, creating a new commit.
		 * 
		 * @param oldPath current path (file or folder)
		 * @param newPath destination path (must not exist)
		 */
		public static void rename(String oldPath, String newPath) { rename(store(), root(), oldPath, newPath, "System", "Auto commit", null); }
		
		/**
		 * Renames (moves) an existing file or folder within the same branch, creating a new commit.
		 * 
		 * @param oldPath current path (file or folder)
		 * @param newPath destination path (must not exist)
		 * @param author  author
		 * @param message commit message
		 */
		public static void rename(String oldPath, String newPath, String author, String message) { rename(store(), root(), oldPath, newPath, author, message, null); }
		
		/**
		 * Renames (moves) an existing file or folder within the same branch, creating a new commit.
		 *
		 * @param store   storage backend
		 * @param root    bare repo root
		 * @param oldPath current path (file or folder)
		 * @param newPath destination path (must not exist)
		 * @param author  author
		 * @param message commit message
		 * @param branch  target branch (null/empty => HEAD)
		 */
		public static void rename(Storage.Type store, String root, String oldPath, String newPath, String author, String message, String branch)
		{
			synchronized (store)
			{
				oldPath = Storage.normalize(oldPath);
				newPath = Storage.normalize(newPath);
				if( Objects.equals(oldPath, newPath) ) return;

				String latestTreeSha = latestTree(store, root, branch);
				if( latestTreeSha == null ) throw new IllegalArgumentException("Branch not found");

				// Resolve source entry (file or dir) and forbid destination if it exists (file or dir)
				Triple<String, String, String> srcEntry = findEntry(store, root, oldPath, branch);
				if( srcEntry == null ) throw new IllegalArgumentException("Source does not exist");
				if( findEntry(store, root, newPath, branch) != null ) throw new IllegalArgumentException("Destination already exists");

				// If source is a directory, forbid moving inside itself
				if( srcEntry.a.endsWith("40000") )
				{
					if( newPath.startsWith(oldPath.endsWith("/") ? oldPath : oldPath + "/") )
						throw new IllegalArgumentException("Destination is inside the source folder");
				}

				// Split paths
				LinkedList<String> oldParts = new LinkedList<>();
				for( String s : StringUtils.split(oldPath, "/") ) oldParts.add(s);
				LinkedList<String> newParts = new LinkedList<>();
				for( String s : StringUtils.split(newPath, "/") ) newParts.add(s);
				if( oldParts.isEmpty() || newParts.isEmpty() ) throw new IllegalArgumentException("Invalid paths");

				// Longest common prefix
				int longestCommonPrefix = 0;
				while( longestCommonPrefix < oldParts.size() && longestCommonPrefix < newParts.size()
						&& Objects.equals(oldParts.get(longestCommonPrefix), newParts.get(longestCommonPrefix)) )
					longestCommonPrefix++;

				// Build COMMON spine from root to LCA (inclusive). Tuple<nameOrNullAtRoot, entries>
				LinkedList<Tuple<String, List<Triple<String, String, String>>>> common = new LinkedList<>();
				common.add(Tuple.of(null, decodeTree(object(store, root, latestTreeSha).b))); // root entries

				String walkSha = latestTreeSha;
				for( int d = 0; d < longestCommonPrefix; d++ )
				{
					String name = oldParts.get(d);
					Triple<String, String, String> dir = ListUtils.find(common.getLast().b, e -> e.a.endsWith("40000") && e.b.equals(name));
					if( dir == null ) throw new IllegalStateException("Broken common spine at: " + name);
					walkSha = dir.c;
					common.add(Tuple.of(name, decodeTree(object(store, root, walkSha).b)));
				}
				// LCA entries = common.getLast().b

				// REMOVE chain: from old parent down to just above the leaf (so we mutate the parent first)
				LinkedList<Tuple<String, List<Triple<String, String, String>>>> remove = new LinkedList<>();
				if( oldParts.size() - 2 >= longestCommonPrefix )
				{
					List<Triple<String, String, String>> curEntries = common.getLast().b;
					for( int d = longestCommonPrefix; d <= oldParts.size() - 2; d++ )
					{
						String seg = oldParts.get(d);
						Triple<String, String, String> dir = ListUtils.find(curEntries, e -> e.a.endsWith("40000") && e.b.equals(seg));
						if( dir == null ) throw new IllegalStateException("Old branch missing at: " + seg);
						List<Triple<String, String, String>> childEntries = decodeTree(object(store, root, dir.c).b);
						remove.add(Tuple.of(seg, childEntries));
						curEntries = childEntries;
					}
				}

				// ADD chain: from LCA down to new parent (create missing parents)
				LinkedList<Tuple<String, List<Triple<String, String, String>>>> add = new LinkedList<>();
				{
					List<Triple<String, String, String>> curEntries = common.getLast().b;
					for( int d = longestCommonPrefix; d <= newParts.size() - 2; d++ )
					{
						String seg = newParts.get(d);
						Triple<String, String, String> dir = ListUtils.find(curEntries, e -> e.a.endsWith("40000") && e.b.equals(seg));
						if( dir == null )
						{
							// create placeholder child entries (empty dir)
							List<Triple<String, String, String>> emptyEntries = new ArrayList<>();
							add.add(Tuple.of(seg, emptyEntries));
							// synthetic reference so we can continue walking
							curEntries.add(Triple.of("040000", seg, "<pending>"));
						}
						else
						{
							List<Triple<String, String, String>> childEntries = decodeTree(object(store, root, dir.c).b);
							add.add(Tuple.of(seg, childEntries));
							curEntries = childEntries;
						}
					}
				}

				String oldLeafName = oldParts.getLast();
				String newLeafName = newParts.getLast();
				final String movedMode = srcEntry.a;    // keep original mode (file/dir/symlink/submodule)
				final String movedSha  = srcEntry.c;    // reattach same object/subtree

				// Fast path: same parent, just rename entry
				boolean sameParent = (oldParts.size() == newParts.size() && longestCommonPrefix == oldParts.size() - 1);
				if( sameParent )
				{
					List<Triple<String, String, String>> parentEntries = common.getLast().b;

					// collision at destination name (any type)
					if( ListUtils.find(parentEntries, e -> e.b.equals(newLeafName)) != null )
						throw new IllegalArgumentException("Destination already exists");

					// remove old entry (any type)
					int oldPos = -1;
					for( int i = 0; i < parentEntries.size(); i++ ) if( parentEntries.get(i).b.equals(oldLeafName) ) { oldPos = i; break; }
					if( oldPos < 0 ) throw new IllegalStateException("Old entry vanished in parent");
					parentEntries.remove(oldPos);

					// insert same SHA with new name and original mode
					parentEntries.add(Triple.of(movedMode, newLeafName, movedSha));
					parentEntries.sort(Comparator.comparing(e -> e.b));
					String parentSha = object(store, root, "tree", encodeTree(parentEntries));

					// bubble up through COMMON to root
					String childSha = parentSha;
					for( int up = common.size() - 2; up >= 0; up-- )
					{
						List<Triple<String, String, String>> entries = new ArrayList<>(common.get(up).b);
						String childName = common.get(up + 1).a;
						if( childName != null )
						{
							for( int i = 0; i < entries.size(); i++ )
								if( entries.get(i).a.endsWith("40000") && entries.get(i).b.equals(childName) )
								{ entries.set(i, Triple.of(entries.get(i).a, entries.get(i).b, childSha)); break; }
						}
						entries.sort(Comparator.comparing(e -> e.b));
						childSha = object(store, root, "tree", encodeTree(entries));
					}
					String newRootTreeSha = childSha;
					commit(store, root, newRootTreeSha, author, message, branch);
					return;
				}

				// General case: different parents
				String updatedOldBranchChildSha; // may become null if pruning removes the first differing child under LCA
				{
					// parent entries of the leaf are either last of remove, else LCA
					List<Triple<String, String, String>> curEntries = remove.isEmpty() ? common.getLast().b : remove.getLast().b;

					// Ensure the leaf exists in that parent (any type)
					int pos = -1;
					for( int i = 0; i < curEntries.size(); i++ ) if( curEntries.get(i).b.equals(oldLeafName) ) { pos = i; break; }
					if( pos < 0 ) throw new IllegalStateException("Old entry not found in its parent");
					curEntries.remove(pos);

					boolean prune = curEntries.isEmpty();
					String childSha = null;
					if( !prune )
					{
						curEntries.sort(Comparator.comparing(e -> e.b));
						childSha = object(store, root, "tree", encodeTree(curEntries));
					}

					// bubble towards LCA across remove chain (parent-of-leaf up to just below LCA), pruning empty dirs
					for( int i = remove.size() - 1; i >= 0; i-- )
					{
						String dirName = remove.get(i).a;
						List<Triple<String, String, String>> parentEntries =
								(i == 0) ? new ArrayList<>(common.getLast().b) : new ArrayList<>(remove.get(i - 1).b);

						int idx = -1;
						for( int k = 0; k < parentEntries.size(); k++ )
							if( parentEntries.get(k).a.endsWith("40000") && parentEntries.get(k).b.equals(dirName) )
							{ idx = k; break; }

						if( idx < 0 ) throw new IllegalStateException("Ancestor dir missing on old branch: " + dirName);

						if( prune )
						{
							parentEntries.remove(idx);
							if( parentEntries.isEmpty() )
							{
								prune = true;
								childSha = null;
							}
							else
							{
								parentEntries.sort(Comparator.comparing(e -> e.b));
								childSha = object(store, root, "tree", encodeTree(parentEntries));
								prune = false;
							}
						}
						else
						{
							Triple<String, String, String> e = parentEntries.get(idx);
							parentEntries.set(idx, Triple.of(e.a, e.b, childSha));
							parentEntries.sort(Comparator.comparing(e2 -> e2.b));
							childSha = object(store, root, "tree", encodeTree(parentEntries));
						}
					}
					updatedOldBranchChildSha = childSha; // null if the first differing child under LCA got pruned away
				}

				// Destination branch: create missing parents, insert the entry with original mode+sha, bubble up to LCA
				String updatedNewBranchChildSha;
				{
					List<Triple<String, String, String>> parentEntriesAtLevel = common.getLast().b;

					// descend via ADD chain creating dirs as needed (already represented in 'add')
					for( int i = 0; i <= add.size() - 1; i++ )
					{
						String seg = add.get(i).a;
						List<Triple<String, String, String>> entriesHere = add.get(i).b;

						Triple<String, String, String> existing = ListUtils.find(parentEntriesAtLevel, e -> e.a.endsWith("40000") && e.b.equals(seg));
						if( existing == null )
						{
							// write empty child dir
							String newDirSha = object(store, root, "tree", encodeTree(entriesHere));
							parentEntriesAtLevel.add(Triple.of("040000", seg, newDirSha));
							parentEntriesAtLevel.sort(Comparator.comparing(e -> e.b));
							// write parent to stabilize state (helps when bubbling later)
							object(store, root, "tree", encodeTree(parentEntriesAtLevel));
							// descend into the new empty dir
							parentEntriesAtLevel = entriesHere;
						}
						else
						{
							parentEntriesAtLevel = entriesHere;
						}
					}

					// At new parent: forbid collision on newLeafName (file or dir)
					if( ListUtils.find(parentEntriesAtLevel, e -> e.b.equals(newLeafName)) != null )
						throw new IllegalArgumentException("Destination already exists");

					// Insert with original mode + sha (works for blob/dir/symlink/submodule)
					parentEntriesAtLevel.add(Triple.of(movedMode, newLeafName, movedSha));
					parentEntriesAtLevel.sort(Comparator.comparing(e -> e.b));
					String childSha = object(store, root, "tree", encodeTree(parentEntriesAtLevel));

					// Bubble up along ADD chain to LCA
					for( int i = add.size() - 1; i >= 0; i-- )
					{
						String dirName = add.get(i).a;
						List<Triple<String, String, String>> parentEntries =
								(i == 0) ? new ArrayList<>(common.getLast().b) : new ArrayList<>(add.get(i - 1).b);

						int idx = -1;
						for( int k = 0; k < parentEntries.size(); k++ )
							if( parentEntries.get(k).a.endsWith("40000") && parentEntries.get(k).b.equals(dirName) )
							{ idx = k; break; }

						if( idx < 0 )
							parentEntries.add(Triple.of("040000", dirName, childSha));
						else
						{
							Triple<String, String, String> e = parentEntries.get(idx);
							parentEntries.set(idx, Triple.of(e.a, e.b, childSha));
						}
						parentEntries.sort(Comparator.comparing(e -> e.b));
						childSha = object(store, root, "tree", encodeTree(parentEntries));
					}
					updatedNewBranchChildSha = childSha;
				}

				// Stitch at LCA and bubble to root
				{
					List<Triple<String, String, String>> lcaEntries = new ArrayList<>(common.getLast().b);

					// Old child under LCA: replace with updatedOldBranchChildSha, or remove if pruned entirely
					if( longestCommonPrefix < oldParts.size() )
					{
						String oldChildName = oldParts.get(longestCommonPrefix);
						int idx = -1;
						for( int i = 0; i < lcaEntries.size(); i++ )
							if( lcaEntries.get(i).a.endsWith("40000") && lcaEntries.get(i).b.equals(oldChildName) )
							{ idx = i; break; }
						if( idx >= 0 )
						{
							if( updatedOldBranchChildSha == null ) lcaEntries.remove(idx);
							else {
								Triple<String, String, String> e = lcaEntries.get(idx);
								lcaEntries.set(idx, Triple.of(e.a, e.b, updatedOldBranchChildSha));
							}
						}
					}

					// New child under LCA: add or replace with updatedNewBranchChildSha
					if( longestCommonPrefix < newParts.size() )
					{
						String newChildName = newParts.get(longestCommonPrefix);
						int idx = -1;
						for( int i = 0; i < lcaEntries.size(); i++ )
							if( lcaEntries.get(i).a.endsWith("40000") && lcaEntries.get(i).b.equals(newChildName) )
							{ idx = i; break; }
						if( idx < 0 )
							lcaEntries.add(Triple.of("040000", newChildName, updatedNewBranchChildSha));
						else {
							Triple<String, String, String> e = lcaEntries.get(idx);
							lcaEntries.set(idx, Triple.of(e.a, e.b, updatedNewBranchChildSha));
						}
					}

					lcaEntries.sort(Comparator.comparing(e -> e.b));
					String childSha = object(store, root, "tree", encodeTree(lcaEntries));

					for( int up = common.size() - 2; up >= 0; up-- )
					{
						List<Triple<String, String, String>> entries = new ArrayList<>(common.get(up).b);
						String childName = common.get(up + 1).a;
						if( childName != null )
						{
							for( int i = 0; i < entries.size(); i++ )
								if( entries.get(i).a.endsWith("40000") && entries.get(i).b.equals(childName) )
								{ entries.set(i, Triple.of(entries.get(i).a, entries.get(i).b, childSha)); break; }
						}
						entries.sort(Comparator.comparing(e -> e.b));
						childSha = object(store, root, "tree", encodeTree(entries));
					}
					String newRootTreeSha = childSha;
					commit(store, root, newRootTreeSha, author, message, branch);
				}
			}
		}

		/**
		 * Renames an existing folder within the same branch, creating a new commit reflecting the move.
		 * 
		 * @param store the storage backend
		 * @param root the root path of the bare Git repository
		 * @param oldPath the current file path
		 * @param newPath the new file path
		 * @param author the author attributions
		 * @param message the commit message
		 * @param branch the target branch (null or empty implies HEAD)
		 */
		/*public static void renameFolder2(Storage.Type store, String root, String oldPath, String newPath, String author, String message, String branch)
		{
			synchronized (store)
			{
				oldPath = Storage.normalize(oldPath);
				newPath = Storage.normalize(newPath);
				if( Objects.equals(oldPath, newPath) ) return; // identical path
				
				if( newPath.startsWith(oldPath.endsWith("/") ? oldPath : oldPath + "/") )
					throw new IllegalArgumentException("Destination is inside the source folder");
				
				String latestTreeSha = latestTree(store, root, branch);
				if( latestTreeSha == null ) throw new IllegalArgumentException("Branch not found");
				
				if( findEntry(store, root, newPath, branch) != null )
					throw new IllegalArgumentException("Destination already exists");
				
				String source = findFolder(store, root, oldPath, branch);
				if( source == null )
					throw new IllegalArgumentException("Source does not exist");
				
				LinkedList<String> oldParts = new LinkedList<>();
				for( String s : StringUtils.split(oldPath, "/") ) oldParts.add(s);
				LinkedList<String> newParts = new LinkedList<>();
				for( String s : StringUtils.split(newPath, "/") ) newParts.add(s);
				
				// first find the common path
				// path name -> list of entries (mode, name, sha)
				LinkedList<Tuple<String, List<Triple<String, String, String>>>> common = new LinkedList<>();
				common.addFirst(Tuple.of(null, decodeTree(object(store, latestTreeSha).b)));
				for( int o = 0, n = 0; o < oldParts.size() && n < newParts.size(); o++, n++ )
				{
					String name = oldParts.get(o); 
					if( !name.equals(newParts.get(n)) ) break;
					
					Triple<String, String, String> dir = ListUtils.find(common.getLast().b, (e) -> e.a.endsWith("40000") && e.b.equals(name));
					common.add(Tuple.of(name, decodeTree(object(store, dir.c).b)));
				}
				
				// now dig deeper for remove
				LinkedList<Tuple<String, List<Triple<String, String, String>>>> remove = new LinkedList<>();
				for( int o = common.size()-1; o < oldParts.size(); o++ )
				{
					String name = oldParts.get(o); 
					
					Triple<String, String, String> dir = ListUtils.find(
						remove.size() == 0 ? common.getLast().b : remove.getLast().b, (e) -> e.a.endsWith("40000") && e.b.equals(name));
					remove.add(Tuple.of(name, decodeTree(object(store, dir.c).b)));
				}
				if( remove.size() == 0 ) throw new IllegalStateException("Replaced subtree depth cannot be zero");
				
				// now dig deeper for add
				LinkedList<Tuple<String, List<Triple<String, String, String>>>> add = new LinkedList<>();
				for( int n = common.size()-1; n < newParts.size()-1; n++ ) // -1 because the last part does not exist, this is the one we need to create
				{
					String name = newParts.get(n); 
					
					Triple<String, String, String> dir = ListUtils.find(
						add.size() == 0 ? common.getLast().b : add.getLast().b, (e) -> e.a.endsWith("40000") && e.b.equals(name));
					add.add(Tuple.of(name, decodeTree(object(store, dir.c).b)));
				}
				
				// now do the remove changes
				Tuple<String, List<Triple<String, String, String>>> preserve = remove.removeLast(); // this is the old dir to preserve
				while( remove.size() > 0 )
				{
					// rebuild list of entries, save the tree and hook it up to its parent until we hit common
					// walking back up (removeLast)
				}
				
				// now do the insert changes
				while( add.size() > 0 )
				{
					// rebuild list of entries, save the tree and hook it up starting from common
					// walking down (removeFirst)
					// hook preserve to the last add
				}
				
				// now do the common changes
				while( common.size() > 0 )
				{
					// rebuild list of entries, save the tree and hook it up to its parent until the end
					// walking back up (removeLast)
				}
				
				String newRootTreeSha = null;
				
				commit(store, root, newRootTreeSha, author, message, branch);
			}
		}*/
		
		/**
		 * Renames an existing file within the HEAD, creating a new commit reflecting the move.
		 * Directory-to-file or file-to-directory renames are not supported and will throw.
		 * 
		 * @param oldPath the current file path
		 * @param newPath the new file path
		 */
		//public static void renameFile(String oldPath, String newPath) { renameFile(store(), root(), oldPath, newPath, "System", "Auto commit", null); }
		
		/**
		 * Renames an existing file within the HEAD, creating a new commit reflecting the move.
		 * Directory-to-file or file-to-directory renames are not supported and will throw.
		 * 
		 * @param oldPath the current file path
		 * @param newPath the new file path
		 * @param author the author attributions
		 * @param message the commit message
		 */
		//public static void renameFile(String oldPath, String newPath, String author, String message) { renameFile(store(), root(), oldPath, newPath, author, message, null); }
		
		/**
		 * Renames an existing file within the HEAD, creating a new commit reflecting the move.
		 * Directory-to-file or file-to-directory renames are not supported and will throw.
		 * 
		 * @param store the storage backend
		 * @param oldPath the current file path
		 * @param newPath the new file path
		 */
		//public static void renameFile(Storage.Type store, String oldPath, String newPath) { renameFile(store, "", oldPath, newPath, "System", "Auto commit", null); }
		
		/**
		 * Renames an existing file within the HEAD, creating a new commit reflecting the move.
		 * Directory-to-file or file-to-directory renames are not supported and will throw.
		 * 
		 * @param store the storage backend
		 * @param oldPath the current file path
		 * @param newPath the new file path
		 * @param author the author attributions
		 * @param message the commit message
		 */
		//public static void renameFile(Storage.Type store, String oldPath, String newPath, String author, String message) { renameFile(store, "", oldPath, newPath, author, message, null); }
		
		/**
		 * Renames an existing file within the same branch, creating a new commit reflecting the move.
		 * Directory-to-file or file-to-directory renames are not supported and will throw.
		 * 
		 * @param store the storage backend
		 * @param oldPath the current file path
		 * @param newPath the new file path
		 * @param author the author attributions
		 * @param message the commit message
		 * @param branch the target branch (null or empty implies HEAD)
		 */
		//public static void renameFile(Storage.Type store, String oldPath, String newPath, String author, String message, String branch) { renameFile(store, "", oldPath, newPath, author, message, branch); }
		
		/**
		 * Renames an existing file within the same branch, creating a new commit reflecting the move.
		 * Directory-to-file or file-to-directory renames are not supported and will throw.
		 * 
		 * @param store the storage backend
		 * @param root the root path of the bare Git repository
		 * @param oldPath the current file path
		 * @param newPath the new file path
		 * @param author the author attributions
		 * @param message the commit message
		 * @param branch the target branch (null or empty implies HEAD)
		 */
		/*public static void renameFile(Storage.Type store, String root, String oldPath, String newPath, String author, String message, String branch)
		{
			synchronized (store)
			{
				oldPath = Storage.normalize(oldPath);
				newPath = Storage.normalize(newPath);
				if( Objects.equals(oldPath, newPath) ) return; // identical path
				
				String latestTreeSha = latestTree(store, root, branch);
				if( latestTreeSha == null ) throw new IllegalArgumentException("Branch not found");
				
				LinkedList<String> oldParts = new LinkedList<>();
				for( String s : StringUtils.split(oldPath, "/") ) oldParts.add(s);
				LinkedList<String> newParts = new LinkedList<>();
				for( String s : StringUtils.split(newPath, "/") ) newParts.add(s);
				
				String blobSha = findFile(store, root, oldPath, branch);
				if( blobSha == null ) throw new IllegalArgumentException("File not found");
		
				String newTreeSha = rebuildTreeRename(store, root, latestTreeSha, oldParts, newParts, blobSha);
				commit(store, root, newTreeSha, author, message, branch);
			}
		}*/
		
		/**
		 * Rebuilds the tree structure to rename a file (move from old path to new path).
		 *
		 * @param store the storage backend
		 * @param root the root path of the bare Git repository
		 * @param treeSha the current tree sha
		 * @param oldPath the original file path
		 * @param newPath the new file path
		 * @param blobSha the file's blob sha (usually unchanged).
		 * @return the new root tree sha
		 */
		/*private static String rebuildTreeRename(Storage.Type store, String root, String treeSha, LinkedList<String> oldPath, LinkedList<String> newPath, String blobSha)
		{
			String oldName = oldPath.peekFirst();
			String newName = newPath.peekFirst();
			
			if( Objects.equals(newName, oldName) )
			{
				// Common path to both
				oldPath.removeFirst();
				newPath.removeFirst();
				
				if( oldPath.isEmpty() && newPath.isEmpty() ) return treeSha; // same file so keep the same tree
				else if( newPath.isEmpty() )
					throw new IllegalArgumentException("Cannot rename a file as a parent directory name. Clear the directory first, then add the file.");
				else if( oldPath.isEmpty() )
					throw new IllegalArgumentException("Cannot rename a file as a deeper directory name. Remove the file and add it after.");
				
				List<Triple<String, String, String>> entries = (treeSha == null ? new ArrayList<>() : decodeTree(content(store, root, "tree", treeSha)));
				
				// intermediate directory
				boolean found = false;
				for( Triple<String, String, String> entry : entries )
				{
					if( entry.b.equals(newName) && entry.a.equals("040000") )
					{
						entry.c = rebuildTreeRename(store, root, entry.c, oldPath, newPath, blobSha);
						found = true;
						break;
					}
				}
				if( !found )
					throw new IllegalArgumentException("Cannot rename missing file");
				
				return object(store, root, "tree", encodeTree(entries));
			}
			else
			{
				// Divergence point: insert + remove on current subtree
				String tempTreeSha = rebuildTreeInsert(store, root, treeSha, blobSha, newPath);
				return rebuildTreeRemove(store, root, tempTreeSha, oldPath);
			}
		}*/
		
		/**
		 * Returns the list of affected files between two commits.
		 * 
		 * @param store the storage backend
		 * @param root the root path of the bare Git repository
		 * @param base the reference commit to walk back to (excluded)
		 * @param head the reference commit to consider changes from (included)
		 * @return the list of affected files (path, previous content, new content). If the same file was modified multiple times, only the content closest to the head is considered. If a file was deleted, the content is null.
		 */
		static Set<Triple<String, byte[], byte[]>> affectedFiles(Storage.Type store, String root, String base, String head)
		{
			String newTree = commitTree(store, root, head);
			String oldTree = commitTree(store, root, base);
			return diffTrees(store, root, newTree, oldTree, "");
		}
		
		/**
		 * Returns the list of affected files between two commits.
		 * 
		 * @param store the storage backend
		 * @param root the root path of the bare Git repository
		 * @param base the reference commit to walk back to (excluded)
		 * @param head the reference commit to consider changes from (included)
		 * @return the list of affected files (path, previous content, new content). If the same file was modified multiple times, only the content closest to the head is considered. If a file was deleted, the content is null.
		 */
		static Set<Triple<String, byte[], byte[]>> affectedFiles_OLD(Storage.Type store, String root, String base, String head)
		{
			Set<String> seenCommits = new HashSet<>();
			Set<Triple<String, byte[], byte[]>> result = new HashSet<>();
			Deque<String> stack = new ArrayDeque<>();
			stack.push(head);
			
			while( !stack.isEmpty() )
			{
				String sha = stack.pop();
				if( sha.equals(base) || !seenCommits.add(sha) ) continue;
				
				// fetch the commit object
				Tuple<String, byte[]> commit = object(store, root, sha);
				if( commit == null || !"commit".equals(commit.a) ) continue;
				
				// parse the referenced 'tree' and 'parent' commits
				String tree = null;
				List<String> parents = new ArrayList<>();
				String[] lines = new String(commit.b, StandardCharsets.UTF_8).split("\n");
				for( String line : lines )
				{
					if( line.startsWith("tree") ) tree = line.substring(5).trim();
					else if( line.startsWith("parent") ) parents.add(line.substring(7).trim());
					if( line.isBlank() ) break;
				}

				// if no parent, it's the root commit
				String parentTree = null;
				if( !parents.isEmpty() )
				{
					// get the parent tree to compare against
					parentTree = null;
					Tuple<String, byte[]> parentCommit = object(store, root, parents.get(0));
					if( parentCommit == null || !"commit".equals(parentCommit.a) ) throw new IllegalStateException("Invalid parent commit. Repository likely corrupted.");
					lines = new String(parentCommit.b, StandardCharsets.UTF_8).split("\n");
					for( String line : lines )
					{
						if( line.startsWith("tree") ) parentTree = line.substring(5).trim();
						else if( line.isBlank() ) break;
					}
				}

				result.addAll(diffTrees(store, root, tree, parentTree, ""));
				
				stack.addAll(parents);
			}
			
			return result;
		}
		
		/**
		 * Returns the sha of the tree object referenced in a commit
		 * 
		 * @param store the storage backend
		 * @param root the root path of the bare Git repository
		 * @param commit the sha of the commit
		 * @return the sha of the tree object
		 */
		static String commitTree(Storage.Type store, String root, String commit)
		{
			Tuple<String, byte[]> c = object(store, root, commit);
			if( c == null || !"commit".equals(c.a) )
				throw new IllegalArgumentException("Invalid commit: " + commit);
			String[] lines = new String(c.b, StandardCharsets.UTF_8).split("\n");
			for( String line : lines )
			{
				if( line.startsWith("tree") ) return line.substring(5).trim();
				if( line.isBlank() ) break;
			}
			throw new IllegalStateException("No tree in commit: " + commit);
		}
		
		/**
		 * Returns the difference between two trees
		 * 
		 * @param store the storage backend
		 * @param root the root path of the bare Git repository
		 * @param newTreeSha the most recent tree
		 * @param oldTreeSha the oldest tree
		 * @param prefix the path prefix of the current directory
		 * @return the list of modified files (path, previous content, new content). If a file was deleted, the new content is null.
		 */
		static Set<Triple<String, byte[], byte[]>> diffTrees(Storage.Type store, String root, String newTreeSha, String oldTreeSha, String prefix)
		{
			if( prefix == null || prefix.isBlank() ) prefix = "";
			
			Map<String, String> newEntries = listRecursive(store, root, newTreeSha, prefix);
			Map<String, String> oldEntries = (oldTreeSha == null ? Collections.emptyMap() : listRecursive(store, root, oldTreeSha, prefix));

			Set<Triple<String, byte[], byte[]>> diff = new HashSet<>();
			Set<String> allPaths = new HashSet<>();
			allPaths.addAll(newEntries.keySet());
			allPaths.addAll(oldEntries.keySet());
			
			for( String path : allPaths )
			{
				if( path.endsWith("/") ) continue;
				
				String newSha = newEntries.get(path);
				String oldSha = oldEntries.get(path);
				
				if( Objects.equals(newSha, oldSha) ) continue;
				
				byte[] oldBlob = (oldSha == null ? null : content(store, root, "blob", oldSha));
				if( newSha != null )
				{
					// new or modified file
					byte[] newBlob = content(store, root, "blob", newSha);
					diff.add(Triple.of(path, oldBlob, newBlob));
				}
				else
				{
					// deleted file
					diff.add(Triple.of(path, oldBlob, null));
				}
			}
			
			return diff;
		}
		
		/**
		 * Returns the history of all modifications of the specified file path in the HEAD
		 * 
		 * @param path the path to inspect
		 * @return the list of commits (author, date, message, sha)
		 */
		public static List<Quadruple<String, Long, String, String>> history(String path) throws Exception { return history(store(), root(), null, path); }
		
		/**
		 * Returns the history of all modifications of the specified file path in 'main' branch
		 * 
		 * @param store the storage backend
		 * @param root the root path of the bare Git repository
		 * @param path the path to inspect
		 * @return the list of commits (author, date, message, sha)
		 */
		public static List<Quadruple<String, Long, String, String>> history(Storage.Type store, String root, String path) throws Exception { return history(store, root, "main", path); }
		
		/**
		 * Returns the history of all modifications of the specified file path
		 * 
		 * @param store the storage backend
		 * @param root the root path of the bare Git repository
		 * @param ref the branch or tag to start from
		 * @param path the path to inspect
		 * @return the list of commits (author, date, message, sha)
		 */
		public static List<Quadruple<String, Long, String, String>> history(Storage.Type store, String root, String ref, String path) throws Exception
		{
			if( path == null || path.isBlank() || path.endsWith("/") )
				throw new IllegalArgumentException("Invalid path: " + path);
			
			Set<String> seenCommits = new HashSet<>();
			List<Quadruple<String, Long, String, String>> result = new ArrayList<>();
			Deque<String> stack = new ArrayDeque<>();
			
			String sha = latestCommit(store, root, ref);
			if( sha == null ) throw new IllegalArgumentException("Invalid ref: " + ref);
			
			stack.push(sha);
			
			while( !stack.isEmpty() )
			{
				sha = stack.pop();
				if( !seenCommits.add(sha) ) continue;
				
				// fetch the commit object
				Tuple<String, byte[]> commit = object(store, root, sha);
				if( commit == null || !"commit".equals(commit.a) ) continue;
				
				// parse the referenced 'tree' and 'parent' commits
				String tree = null;
				List<String> parents = new ArrayList<>();
				String[] lines = new String(commit.b, StandardCharsets.UTF_8).split("\n");
				for( String line : lines )
				{
					if( line.startsWith("tree") ) tree = line.substring(5).trim();
					else if( line.startsWith("parent") ) parents.add(line.substring(7).trim());
					else if( line.isBlank() ) break;
				}

				// if no parent, it's the root commit
				String parentTree = null;
				Tuple<String, byte[]> parentCommit = null;
				if( !parents.isEmpty() )
				{
					// get the parent tree to compare against
					parentTree = null;
					parentCommit = object(store, root, parents.get(0));
					if( parentCommit == null || !"commit".equals(parentCommit.a) ) throw new IllegalStateException("Invalid parent commit. Repository likely corrupted.");
					lines = new String(parentCommit.b, StandardCharsets.UTF_8).split("\n");
					for( String line : lines )
					{
						if( line.startsWith("tree") ) parentTree = line.substring(5).trim();
						else if( line.isBlank() ) break;
					}
				}

				MessageDigest sha1 = MessageDigest.getInstance("SHA-1");
				for( Triple<String, byte[], byte[]> affected : diffTrees(store, root, tree, parentTree, "") )
				{
					if( !affected.a.equals(path) ) continue;
					
					Quadruple<String, Long, String, String> entry = Quadruple.of(null, null, null, null);
					
					StringBuilder message = new StringBuilder();
					boolean inMessage = false;
					lines = new String(commit.b, StandardCharsets.UTF_8).split("\n");
					for( String line : lines )
					{
						if( inMessage ) message.append(line).append("\n");
						else if( line.startsWith("author") )
						{
							// example: author John Doe <john@example.com> 1722783600 +0200
							String[] tokens = line.substring(7).trim().split(" ");
							if( tokens.length >= 3 )
							{
								entry.a = String.join(" ", Arrays.copyOf(tokens, tokens.length - 2));
								entry.b = Long.parseLong(tokens[tokens.length - 2]) * 1000;
							}
						}
						else if( line.isBlank() ) inMessage = true;
					}
					entry.c = message.toString().trim();
					
					if( affected.c == null ) // file deleted
						entry.d = "";
					else
					{
						sha1.update(("blob " + affected.c.length + "\0").getBytes(StandardCharsets.UTF_8));
						entry.d = sha2hex(sha1.digest(affected.c));
					}
					
					result.add(entry);
				}
				
				stack.addAll(parents);
			}
			
			return result;
		}
	}
	
	/**
	 * Represents higher order operations.
	 *
	 * <ul>
	 *   <li><b>init</b>: create a new bare repository with an initial commit</li>
	 *   <li><b>refs</b>: returns current refs</li>
	 *   <li><b>push</b>: the client pushes data to us</li>
	 *   <li><b>pull</b>: the client requests data from us</li>
	 * </ul>
	 */
	public static class Operations
	{
		/**
		 * Initializes a new bare Git repository
		 * 
		 * @param store the storage backend
		 * @param path the root path of the bare Git repository
		 */
		public static void init(Storage.Type store, String path)
		{
			path = Storage.normalize(path);
			synchronized( store )
			{
				path = Storage.normalize(path);
				if( store.containsEntry(path + "/HEAD") )
					throw new IllegalStateException("Repository already initialized");
				
				store.put(path + "/HEAD", "ref: refs/heads/main\n");
				store.put(path + "/config", "[core]\n"
					+ "\trepositoryformatversion = 0\n"
					+ "\tfilemode = true\n"
					+ "\tbare = true\n");
				store.put(path + "/refs/heads/main", "0000000000000000000000000000000000000000");
				
				Bare.commit(store, path, Bare.object(store, path, "tree", new byte[0]), "System", "Initialize repository", "main");
				
				String welcome = "```\r\n"
						+ "888     888 888b    888 8888888 .d88888b.   .d88888b.  8888888b.  888b    888 \r\n"
						+ "888     888 8888b   888   888  d88P\" \"Y88b d88P\" \"Y88b 888   Y88b 8888b   888 \r\n"
						+ "888     888 88888b  888   888  888     888 888     888 888    888 88888b  888 \r\n"
						+ "888     888 888Y88b 888   888  888     888 888     888 888   d88P 888Y88b 888 \r\n"
						+ "888     888 888 Y88b888   888  888     888 888     888 8888888P\"  888 Y88b888 \r\n"
						+ "888     888 888  Y88888   888  888 Y8b 888 888     888 888 T88b   888  Y88888 \r\n"
						+ "Y88b. .d88P 888   Y8888   888  Y88b.Y8b88P Y88b. .d88P 888  T88b  888   Y8888 \r\n"
						+ " \"Y88888P\"  888    Y888 8888888 \"Y888888\"   \"Y88888P\"  888   T88b 888    Y888 \r\n"
						+ "                                      Y8b                                     \r\n"
						+ "```\r\n"
						+ "\r\n"
						+ "# Uniqorn Git Integration\r\n"
						+ "\r\n"
						+ "This repository is a **bare Git repository** managed by the Uniqorn server.\r\n"
						+ "Push Java source files here and they are instantly compiled and deployed as live REST endpoints.\r\n"
						+ "When you push Java source files here, they are **automatically compiled and published as live REST endpoints** — no extra build steps required.\r\n"
						+ "\r\n"
						+ "## How It Works\r\n"
						+ "\r\n"
						+ "1. On `git push`, the server scans incoming changes.\r\n"
						+ "2. Valid Java files are compiled.\r\n"
						+ "3. Compiled code is deployed as a REST API endpoint within seconds.\r\n"
						+ "\r\n"
						+ "## Rules for File Structure\r\n"
						+ "\r\n"
						+ "- **Java sources must be in**: `/src/[workspace]/[name].java`\r\n"
						+ "- `[workspace]` — acts as the workspace name and **URL prefix** for the endpoint. It cannot contain special characters or subfolders.\r\n"
						+ "- `[name].java` — any valid Java file name containing the API implementation. The file name is unrelated to the endpoint URL.\r\n"
						+ "- Files outside `src/` or non-`.java` files are allowed but **will not be published**.\r\n"
						+ "\r\n"
						+ "## Notes\r\n"
						+ "\r\n"
						+ "- Any updates to a Java file will trigger a recompile and redeploy on push.\r\n"
						+ "- Deleting a Java file will unpublish the endpoint.\r\n"
						+ "- Status and compilation errors will be reported at each push.\r\n"
						+ "";
				Bare.createFile("README.md", welcome.getBytes(StandardCharsets.ISO_8859_1));
			}
		}
		
		/**
		 * Returns the branches, tags and HEAD refs.
		 * 
		 * @param store the storage backend
		 * @param path the root path of the bare Git repository
		 * @return branches, tags and HEAD refs
		 */
		public static Map<String, String> refs(Storage.Type store, String path)
		{
			path = Storage.normalize(path);
			synchronized(store)
			{
				Map<String, String> refs = new HashMap<>();
				path = Storage.normalize(path);
				
				for( String file : store.list(path + "/refs/") )
					refs.put(file.substring(path.length()+1), store.getString(file).trim());
				
				String head = store.getString(path + "/HEAD");
				if( head == null || !head.startsWith("ref: "))
					throw new IllegalStateException("HEAD is not a symbolic ref: " + head);
				
				refs.put("HEAD", store.getString(path + "/refs/heads/" + head.split("/")[2].trim()).trim());
				
				return refs;
			}
		}
		
		/**
		 * Pushes refs and objects to the bare Git repository.
		 *
		 * @param store the storage backend
		 * @param root the root path of the bare Git repository
		 * @param refs the refs to update (ref name -> Tuple(oldSha, newSha))
		 * @param objects the list of Git objects (type, unwrapped content)
		 */
		public static void push(Storage.Type store, String root, Map<String, Tuple<String, String>> refs, List<Tuple<String, byte[]>> objects)
		{
			synchronized (store)
			{
				// Defensive pass: validate all ref updates before writing anything
				for( Map.Entry<String, Tuple<String, String>> entry : refs.entrySet() )
				{
					String ref = Storage.normalize(entry.getKey());
					if( !ref.matches("refs/(heads|tags)/[A-Za-z0-9._-]+") )
						throw new IllegalArgumentException("Invalid ref name: " + ref);

					String oldSha = entry.getValue().a;
					String newSha = entry.getValue().b;

					// Deletion case: skip validation
					if( "0000000000000000000000000000000000000000".equals(newSha) ) continue;

					// Validate new SHA format
					if( !newSha.matches("[a-f0-9]{40}") )
						throw new IllegalArgumentException("Invalid SHA: " + newSha);

					String path = root + "/" + ref;
					if( store.containsEntry(path) )
					{
						String current = store.getString(path).trim();
						if( !current.equals(oldSha) )
							throw new IllegalStateException("Version mismatch. Pull for updates first");
					}
					
					if( !Bare.isAncestor(store, root, oldSha, newSha, objects) )
						throw new IllegalStateException("Non-fast-forward update is not allowed for ref: " + ref + ". Previous sha: " + oldSha + " Next sha: " + newSha);
				}
				
				// Defensive pass: validate all object constraints before writing
				for( Tuple<String, byte[]> obj : objects )
				{
					switch(obj.a)
					{
						case "commit":
						{
							String text = new String(obj.b, StandardCharsets.UTF_8);
							if (!text.startsWith("tree ")) throw new IllegalArgumentException("Invalid commit: missing tree");
							if (!text.contains("\nauthor ")) throw new IllegalArgumentException("Invalid commit: missing author");
							if (!text.contains("\ncommitter ")) throw new IllegalArgumentException("Invalid commit: missing committer");
							if (!text.contains("\n\n")) throw new IllegalArgumentException("Invalid commit: missing message separator");
							break;
						}
						case "tree":
						{
							Bare.decodeTree(obj.b);
							break;
						}
						case "tag":
						{
							String text = new String(obj.b, StandardCharsets.UTF_8);
							if (!text.startsWith("object ")) throw new IllegalArgumentException("Invalid tag: missing object line");
							if (!text.contains("\ntype ")) throw new IllegalArgumentException("Invalid tag: missing type line");
							if (!text.contains("\ntagger ")) throw new IllegalArgumentException("Invalid tag: missing tagger");
							if (!text.contains("\n\n")) throw new IllegalArgumentException("Invalid tag: missing message separator");
							break;
						}
						default: break;
					}
				}
				
				// Write all objects
				Set<String> written = new HashSet<>();
				for( Tuple<String, byte[]> obj : objects )
					written.add(Bare.object(store, root, obj.a, obj.b));
				
				// Apply ref updates
				for( Map.Entry<String, Tuple<String, String>> entry : refs.entrySet() )
				{
					String ref = Storage.normalize(entry.getKey());
					String newSha = entry.getValue().b;
					String path = root + "/" + ref;

					if( "0000000000000000000000000000000000000000".equals(newSha) )
					{
						store.remove(path);
						continue;
					}

					// Refuse to update to unknown object
					if( !written.contains(newSha) && !store.containsEntry(Bare.sha2path(root, newSha)))
						throw new IllegalArgumentException("Missing object: " + newSha);

					store.put(path, newSha);
				}
			}
		}
		
		/**
		 * Generates the list of Git objects needed by the client based on its wants/haves.
		 *
		 * @param store the storage backend
		 * @param root the root path of the bare Git repository
		 * @param wants the set of object SHAs the client wants to receive (typically branch heads)
		 * @param haves the set of object SHAs the client already has
		 * @return a tuple with the common ancestor (haves) and the list of all required objects from that point on
		 */
		public static Tuple<String, List<Tuple<String, byte[]>>> pull_OLD(Storage.Type store, String root, Set<String> wants, Set<String> haves)
		{
			for( String sha : wants )
				if( !sha.matches("[a-f0-9]{40}") )
					throw new IllegalArgumentException("Invalid SHA: " + sha);
			for( String sha : haves )
				if( !sha.matches("[a-f0-9]{40}") )
					throw new IllegalArgumentException("Invalid SHA: " + sha);
			
			Set<String> visited = new HashSet<>();
			List<Tuple<String, byte[]>> result = new LinkedList<>();
			Deque<String> queue = new ArrayDeque<>(wants);

			synchronized(store)
			{
				while( !queue.isEmpty() )
				{
					String sha = queue.removeFirst();
					if( !visited.add(sha) || haves.contains(sha) ) continue;
					
					Tuple<String, byte[]> obj = Bare.object(store, root, sha);
					if (obj == null) continue;
					result.add(obj);
	
					switch (obj.a)
					{
						case "commit":
						{
							String data = new String(obj.b, StandardCharsets.ISO_8859_1);
							for( String line : StringUtils.split(data, "\n") )
							{
								if( line.startsWith("tree ") ) queue.addLast(line.substring(5, 45));
								else if( line.startsWith("parent ") ) queue.addLast(line.substring(7, 47));
							}
							break;
						}
						case "tree":
						{
							int i = 0;
							while( i < obj.b.length )
							{
								// Skip mode
								while( obj.b[i] != ' ' ) i++;
								i++; // skip space
	
								// Skip name
								while( obj.b[i] != 0 ) i++;
								i++; // skip null
	
								// Extract SHA
								if( i + 20 > obj.b.length ) break;
								queue.addLast(Bare.sha2hex(obj.b, i));
								i += 20;
							}
							break;
						}
						case "tag":
						{
							String data = new String(obj.b, StandardCharsets.ISO_8859_1);
							for( String line : StringUtils.split(data, "\n") )
							{
								if( line.startsWith("object ") )
								{
									queue.addLast(line.substring(7, 47));
									break;
								}
							}
							break;
						}
						// case "blob": no references, terminal object
					}
				}
	
				return Tuple.of(null, result);
			}
		}
		
		/**
		 * Minimal set = reachable(wants) minus reachable(haves).
		 * firstCommon = first commit encountered on any wants-path that belongs to the have-commit closure.
		 * - Treat only commits (and peeled tag targets) as frontier markers.
		 * - Include tag objects requested, but do not cross into targets that are already in the frontier.
		 * - Include all tree/subtree/blob objects for any included commit’s tree, unless already in have-object closure.
		 */
		public static Tuple<String, List<Tuple<String, byte[]>>> pull(Storage.Type store, String root, Set<String> wants, Set<String> haves)
		{
			for( String s : wants )
				if( !s.matches("[a-f0-9]{40}") )
					throw new IllegalArgumentException("Invalid SHA: " + s);
			for( String s : haves )
				if( !s.matches("[a-f0-9]{40}") )
					throw new IllegalArgumentException("Invalid SHA: " + s);

			Set<String> ancestors = new HashSet<>();
			Map<String, Tuple<String, byte[]>> delta = new HashMap<>();
			String ack = null;
			synchronized (store)
			{
				// retain only haves that point to commits
				haves.removeIf((sha) -> {
					Tuple<String, byte[]> object = Bare.object(store, root, sha);
					return object == null || !object.a.equals("commit");
				});
				
				// find ancestors of haves
				Deque<String> work = new ArrayDeque<>(haves);
				while( !work.isEmpty() )
				{
					String sha = work.pop();
					if( ancestors.contains(sha) ) continue;
					
					Tuple<String, byte[]> object = Bare.object(store, root, sha);
					if( object == null || !"commit".equals(object.a) ) continue;
					
					for (String line : new String(object.b, StandardCharsets.ISO_8859_1).split("\n"))
					{
						if( line.startsWith("parent ") && line.length() >= 47 )
						{
							String parent = line.substring(7, 47);
							if( ancestors.add(parent) ) work.push(parent);
						}
						else if( line.isEmpty() )
							break;
					}
				}
				
				// add everything from the want until the first found have (if any)
				work = new ArrayDeque<>(wants);
				while( !work.isEmpty() )
				{
					String sha = work.pop();
					if( delta.containsKey(sha) ) continue;
					if( haves.contains(sha) ) { ack = sha; continue; }
					if( ancestors.contains(sha) ) continue;
					
					Tuple<String, byte[]> object = Bare.object(store, root, sha);
					if( object == null ) throw new IllegalArgumentException("Unknown requested object");
					
					switch(object.a)
					{
						case "tag":
						{
							String data = new String(object.b, StandardCharsets.ISO_8859_1);
							for( String line : data.split("\n") )
							{
								if( line.startsWith("object ") && line.length() >= 47 )
								{
									work.push(line.substring(7, 47));
									break;
								}
							}
							break;
						}
						case "commit":
						{
							// in case of branch that is merged, we can skip haves
							// so we need to check if this commit is an ancestor of any have
							
							String data = new String(object.b, StandardCharsets.ISO_8859_1);
							for (String line : data.split("\n"))
							{
								if( line.startsWith("parent ") && line.length() >= 47 )
									work.push(line.substring(7, 47));
								else if (line.startsWith("tree ") && line.length() >= 45)
									work.push(line.substring(5, 45));
							}
							break;
						}
						case "tree":
						{
							for( int i = 0; i < object.b.length; )
							{
								while( i < object.b.length && object.b[i] != ' ') i++; 
								if( i >= object.b.length ) break; 
								i++;
								while( i < object.b.length && object.b[i] != 0) i++;
								if( i >= object.b.length ) break; 
								i++;
								if( i + 20 > object.b.length) break;
								
								work.addLast(Bare.sha2hex(object.b, i));
								i += 20;
							}
							break;
						}
						case "blob":
						{
							break; // nothing to explore
						}
					}
					
					// add to the result
					delta.put(sha, object);
				}
			}
			
			return Tuple.of(ack, new ArrayList<>(delta.values()));
		}

	}
	
	
	/**
	 * Handles wire protocol requests and responses to map to Operations using Smart Http transport.
	 */
	public static class Protocol
	{
		public static void register()
		{
			/* nothing to do */
		}
		
		public static Endpoint.Type refs = new Endpoint.Rest() { }
			.template()
			.summary("Returns GIT refs")
			.description("This endpoint is part of the smart http git protocol and returns the refs requested by the client")
			.add(new Parameter("service")
				.summary("Service")
				.description("The requested service: 'git-upload-pack' or 'git-receive-pack'")
				.format(Parameter.Format.TEXT)
				.optional(false))
			.create()
			.<Rest.Type>cast()
			.process((data, user) ->
			{
				Storage.Type store = store();
				
				synchronized(store)
				{
	//				if( !user.hasRole(Constants.ROLE_CONTRIBUTOR) )
	//					throw new HttpException(403);
					
					if( !data.asString("service").equals("git-upload-pack") && !data.asString("service").equals("git-receive-pack") )
						throw new HttpException(400, "Invalid service request");
					
					Map<String, String> refs = Operations.refs(
						store, 
						root()
						);
	
					byte[] pack = encodeRefsResponse(data.asString("service"), refs);
					
					return Data.map()
						.put("isHttpResponse", true)
						.put("code", 200)
						.put("body", new String(pack, StandardCharsets.ISO_8859_1))
						.put("headers", Data.map().put("content-encoding", null))
						.put("mime", data.asString("service").equals("git-upload-pack") ? "application/x-git-upload-pack-advertisement" : "application/x-git-receive-pack-advertisement");
				}
			})
			.url("/git/info/refs")
			.method("GET")
			;
			
		/**
		 * Encodes the advertised Git refs according to the Smart HTTP protocol.
		 *
		 * @param service the requested service ("git-upload-pack" or "git-receive-pack")
		 * @param refs the refs to advertise (ref name -> object SHA)
		 * @return the full packet-line encoded response
		 */
		private static byte[] encodeRefsResponse(String service, Map<String, String> refs)
		{
			try
			{
				ByteArrayOutputStream out = new ByteArrayOutputStream();
				String capabilities = "";
				if( service.equals("git-upload-pack") )
					capabilities = "multi_ack_detailed no-done side-band-64k agent=uniqorn/1.0";
				else if( service.equals("git-receive-pack") )
					capabilities = "report-status delete-refs atomic side-band-64k agent=uniqorn/1.0";
				else
					throw new HttpException(400, "Invalid service request");

				writePktLine(out, "# service=" + service);
				writeFlush(out);

				boolean first = true;
				for (Map.Entry<String, String> entry : refs.entrySet())
				{
					String sha = entry.getValue();
					String name = entry.getKey();

					String line = first
						? sha + " " + name + "\0" + capabilities
						: sha + " " + name;

					writePktLine(out, line);
					first = false;
				}

				writeFlush(out);
				return out.toByteArray();
			}
			catch (IOException e)
			{
				throw new HttpException(500, "Failed to encode refs");
			}
		}
		
		/**
		 * Writes a pkt-line-encoded string and appends a "\n" character at the end.
		 * Do not use this method for side-band encoding.
		 *
		 * @param out the output stream
		 * @param line the line content (excluding length prefix)
		 */
		private static void writePktLine(OutputStream out, String line) throws IOException
		{
			byte[] bytes = (line+"\n").getBytes(StandardCharsets.UTF_8);
			writePktLine(out, bytes);
		}
		
		/**
		 * Writes a pkt-line-encoded string.
		 *
		 * @param out the output stream
		 * @param line the line content (excluding length prefix)
		 */
		private static void writePktLine(OutputStream out, byte[] line) throws IOException
		{
			if (line.length + 4 > 65520) throw new IOException("pkt-line exceeds maximum allowed size");
			out.write(String.format("%04x", line.length + 4).getBytes(StandardCharsets.US_ASCII));
			out.write(line);
		}

		/**
		 * Writes a flush-pkt ("0000").
		 *
		 * @param out the output stream
		 */
		private static void writeFlush(OutputStream out) throws IOException
		{
			out.write("0000".getBytes(StandardCharsets.US_ASCII));
		}
		
		public static Endpoint.Type upload = new Endpoint.Rest() { }
			.template()
			.summary("Returns GIT objects")
			.description("This endpoint is part of the smart http git protocol and returns the response to a fetch/pull command")
			.create()
			.<Rest.Type>cast()
			.process((data, user, request) ->
			{
				byte[] pack = null;
				Storage.Type store = store();
				
				synchronized(store)
				{
					try
					{
		//				if( !user.hasRole(Constants.ROLE_CONTRIBUTOR) )
		//					throw new HttpException(403, "Invalid credentials");
						
						if( !request.content().get("headers").asString("content-type").equals("application/x-git-upload-pack-request") )
							throw new HttpException(400, "Invalid mime type");
						
						byte[] upload = request.content().get("body").asString().getBytes(StandardCharsets.ISO_8859_1);
						
						Tuple<Set<String>, Set<String>> list = decodeUploadRequest(upload);
						
						Tuple<String, List<Tuple<String, byte[]>>> objects = Operations.pull(
							store, 
							root(),
							list.a,
							list.b);
						
						pack = encodeUploadResponse(objects);
					}
					catch(Exception e)
					{
						Manager.of(Logger.class).info(Git.class, e);
						try( ByteArrayOutputStream out = new ByteArrayOutputStream() )
						{
							writePktLine(out, "ERR " + (e instanceof HttpException ? ((HttpException)e).data : e.getMessage()));
							writeFlush(out);
							pack = out.toByteArray();
						}
						catch (IOException x){ /* this never happens */ }
					}
					
					return Data.map()
						.put("isHttpResponse", true)
						.put("code", 200)
						.put("body", new String(pack, StandardCharsets.ISO_8859_1))
						.put("headers", Data.map().put("content-encoding", null))
						.put("mime", "application/x-git-upload-pack-result");
				}
			})
			.url("/git/git-upload-pack")
			.method("POST")
			;
	
		/**
		 * Decodes a Git upload-pack request to extract the wants and haves.
		 *
		 * @param raw the raw request body bytes
		 * @return a tuple with Set&lt;want&gt; and Set&lt;have&gt;
		 */
		private static Tuple<Set<String>, Set<String>> decodeUploadRequest(byte[] raw)
		{
			Set<String> wants = new LinkedHashSet<>();
			Set<String> haves = new LinkedHashSet<>();

			int i = 0;
			while( i < raw.length )
			{
				if( i + 4 > raw.length ) throw new HttpException(400, "Corrupted or invalid pack data header");
				int len = Integer.parseInt(new String(raw, i, 4, StandardCharsets.US_ASCII), 16);
				if( len == 0 ) { i += 4; continue; } // flush packet
				if( i + len > raw.length ) throw new HttpException(400, "Corrupted or invalid pack data length");

				String line = new String(raw, i + 4, len - 4, StandardCharsets.UTF_8).trim();
				if( line.startsWith("want ") )
				{
					if( line.length() < 45 ) throw new HttpException(400, "Corrupted or invalid pack data line");
					// first line might include capabilities after the SHA
					String[] parts = line.split(" ");
					if( parts.length >= 2 )
					{
						// check that we have required capabilities
						boolean hasNoDone = false;
						boolean hasSideBand = false;
						boolean hasMultiAck = false;
						
						for( String part : parts )
						{
							if( part.equals("no-done") ) hasNoDone = true;
							else if( part.equals("side-band-64k") ) hasSideBand = true;
							else if( part.equals("multi_ack_detailed") ) hasMultiAck = true;
						}
						
						if( !hasNoDone || !hasSideBand || !hasMultiAck )
							throw new HttpException(400, "Missing required capabilities: multi_ack_detailed no-done side-band-64k");
						
						wants.add(parts[1]);
					}
					else if( parts.length == 1 )
						wants.add(parts[0].substring(5));
				}
				else if( line.startsWith("have ") )
				{
					if( line.length() < 45 ) throw new HttpException(400, "Corrupted or invalid pack data line");
					haves.add(line.substring(5, 45));
				}
				else if( line.equals("done") )
				{
					// ignore; marks end of negotiation
				}

				i += len;
			}

			return Tuple.of(wants, haves);
		}
		
		/**
		 * Encodes a list of Git objects as a packfile upload response.
		 *
		 * @param objects the list of Git objects (type, unwrapped content) and the sha of the matched "haves" (can be null)
		 * @return a full packfile wrapped in a side-band stream
		 */
		private static byte[] encodeUploadResponse(Tuple<String, List<Tuple<String, byte[]>>> result)
		{
			try
			{
				String match = result.a;
				List<Tuple<String, byte[]>> objects = result.b;
				
				ByteArrayOutputStream pack = new ByteArrayOutputStream();
				
				try( DataOutputStream out = new DataOutputStream(pack) )
				{
					// Write packfile header
					out.writeBytes("PACK");				// 4-byte signature
					out.writeInt(2);					   // version 2
					out.writeInt(objects.size());		  // number of objects
	
					for( Tuple<String, byte[]> obj : objects )
					{
						String type = obj.a;
						byte[] content = obj.b;
						int typeCode;
	
						switch (type)
						{
							case "commit": typeCode = 1; break;
							case "tree":   typeCode = 2; break;
							case "blob":   typeCode = 3; break;
							case "tag":	typeCode = 4; break;
							default: throw new IllegalArgumentException("Unsupported object type: " + type);
						}
	
						// Write object header: variable-length encoding
						int size = content.length;
						int first = (typeCode << 4) | (size & 0x0F);
						size >>>= 4;
						if (size == 0)
							out.writeByte(first);
						else
						{
							out.writeByte(first | 0x80);
							while (true)
							{
								int next = size & 0x7F;
								size >>>= 7;
								if (size == 0)
								{
									out.writeByte(next);
									break;
								}
								out.writeByte(next | 0x80);
							}
						}
	
						// Compress content (zlib deflate)
						ByteArrayOutputStream deflated = new ByteArrayOutputStream();
						try (DeflaterOutputStream deflater = new DeflaterOutputStream(deflated))
						{
							deflater.write(content);
						}
	
						out.write(deflated.toByteArray());
					}
				}
				catch (Exception e)
				{
					throw new RuntimeException("Failed to generate upload-pack response", e);
				}
				
				// Trailer: SHA-1 of entire packfile
				MessageDigest sha1 = MessageDigest.getInstance("SHA-1");
				sha1.update(pack.toByteArray());
				pack.write(sha1.digest());
				byte[] packed = pack.toByteArray();
				
				// ======================== START RESPONSE
				pack.reset();
				
				if( match != null )
				{
					writePktLine(pack, "ACK " + match + " ready");
					writePktLine(pack, "ACK " + match);
				}
				else
					writePktLine(pack, "NAK");
				
				final int MAX_PAYLOAD = 65515;
				int off = 0;
				while( off < packed.length )
				{
					int n = Math.min(MAX_PAYLOAD, packed.length - off);

					// pkt-line length = 4 + 1(band) + n
					int totalLen = 4 + 1 + n;
					String lenHex = String.format("%04x", totalLen);
					pack.write(lenHex.getBytes(StandardCharsets.US_ASCII));
					pack.write(0x01); // band 1 = pack data
					pack.write(packed, off, n);
					off += n;
				}

				writeFlush(pack);
				return pack.toByteArray();
			}
			catch(Exception e)
			{
				throw new RuntimeException("Failed to generate upload-pack response", e);
			}
		}
		
		public static Endpoint.Type receive = new Endpoint.Rest() { }
			.template()
			.summary("Accepts GIT objects")
			.description("This endpoint is part of the smart http git protocol and accepts objects for a push command")
			.create()
			.<Rest.Type>cast()
			.process((data, user, request) ->
			{
				byte[] response = null;
				Storage.Type store = store();
				
				synchronized(store)
				{
					try
					{
		//				if( !user.hasRole(Constants.ROLE_CONTRIBUTOR) )
		//					throw new HttpException(403, "Invalid credentials");
						
						if( !request.content().get("headers").asString("content-type").equals("application/x-git-receive-pack-request") )
							throw new HttpException(400, "Invalid mime type");
						
						byte[] receive = request.content().get("body").asString().getBytes(StandardCharsets.ISO_8859_1);
						
						Tuple<Map<String, Tuple<String, String>>, List<Tuple<String, byte[]>>> list = decodeReceiveRequest(receive);
						Map<String, Tuple<String, String>> refs = list.a;
						List<Tuple<String, byte[]>> objects = list.b;
						
						Operations.push(
							store, 
							root(),
							refs,
							objects);
						
						String status = null;
						Tuple<String, String> main = refs.get("refs/heads/main");
						if( main == null )
						{
							status = "No changes detected on 'main' branch.\nNothing to deploy.";
						}
						else
						{
							status = Sync.apply(Bare.affectedFiles(
								store, 
								root(),
								main.a,
								main.b));
						}
						
						response = encodeReceiveResponse(refs, status);
					}
					catch(Exception e)
					{
						Manager.of(Logger.class).info(Git.class, e);
						response = encodeReceiveError((e instanceof HttpException ? ((HttpException)e).data.toString() : e.getMessage()));
					}
					
					return Data.map()
						.put("isHttpResponse", true)
						.put("code", 200)
						.put("body", new String(response, StandardCharsets.ISO_8859_1))
						.put("headers", Data.map().put("content-encoding", null))
						.put("mime", "application/x-git-receive-pack-result");
				}
			})
			.url("/git/git-receive-pack")
			.method("POST")
			;
			
		/**
		 * Decodes a receive-pack request from a Git client.
		 *
		 * @param data The raw byte array of the request body.
		 * @return Tuple of (refs, objects), where refs maps ref name -> (oldSha, newSha), and objects are (type, content)
		 * @throws IllegalArgumentException if deltas or invalid data is found
		 */
		private static Tuple<Map<String, Tuple<String, String>>, List<Tuple<String, byte[]>>> decodeReceiveRequest(byte[] data)
		{
			Map<String, Tuple<String, String>> refs = new HashMap<>();
			Map<Integer, Tuple<String, byte[]>> objects = new HashMap<>();
			int pos = 0;

			// === 1. Decode pkt-lines (refs)
			while( true )
			{
				if( pos + 4 > data.length ) throw new IllegalArgumentException("Unexpected end of pkt-line");
				int len = Integer.parseInt(new String(data, pos, 4, StandardCharsets.US_ASCII), 16);
				pos += 4;
				if( len == 0 ) break; // flush-pkt
				if( pos + len - 4 > data.length ) throw new IllegalArgumentException("Incomplete pkt-line");

				String line = new String(data, pos, len - 4, StandardCharsets.UTF_8);
				pos += len - 4;

				String[] parts = line.split("\0", 2);
				
				// check capabilities
				if( parts.length == 2 && (!parts[1].contains("report-status") || !parts[1].contains("side-band-64k")) )
					throw new RuntimeException("Client must support 'report-status' and 'side-band-64k' capabilities");
				
				String[] tokens = parts[0].trim().split(" ");
				if( tokens.length == 3 )
					refs.put(tokens[2], Tuple.of(tokens[0], tokens[1]));
				else
					throw new RuntimeException("Malformed pkt-line");
			}

			// === 2. Check PACK header
			if( pos + 12 > data.length || 
				data[pos] != 'P' || data[pos+1] != 'A' || data[pos+2] != 'C' || data[pos+3] != 'K' )
				throw new IllegalArgumentException("Missing PACK header");

			int version = ((data[pos+4] & 0xFF) << 24) | ((data[pos+5] & 0xFF) << 16) | ((data[pos+6] & 0xFF) << 8) | (data[pos+7] & 0xFF);
			int count = ((data[pos+8] & 0xFF) << 24) | ((data[pos+9] & 0xFF) << 16) | ((data[pos+10] & 0xFF) << 8) | (data[pos+11] & 0xFF);
			pos += 12;

			if( version != 2 )
				throw new IllegalArgumentException("Unsupported Git packfile version: " + version);

			// === 3. Extract objects
			for( int i = 0; i < count; i++ )
			{
				int startOfObject = pos - 1; // needed for OFS deltas
				int b = data[pos++] & 0xFF;
				int type = (b >> 4) & 0x07;
				
				// skip the size, we dont need it
				while ((b & 0x80) != 0)
					b = data[pos++] & 0xFF;
				
				Tuple<String, byte[]> deltaBaseObject = null;
				if( type == 6 )
				{
					// this is OFS_DELTA
					int c = data[pos++] & 0xFF;
					int offset = c & 0x7F;
					while( (c & 0x80) != 0 )
					{
						c = data[pos++] & 0xFF;
						offset = ((offset + 1) << 7) | (c & 0x7F);
					}
					int baseOffset = startOfObject - offset;
					deltaBaseObject = objects.get(baseOffset);
				}
				else if( type == 7 )
				{
					// this is REF_DELTA
					deltaBaseObject = Bare.object(
						store(), 
						root(),
						Bare.sha2hex(data, pos));
					pos += 20;
				}
				
				int compressedStart = pos;
				
				Inflater inf = new Inflater();
				try {
					inf.setInput(data, compressedStart, data.length - compressedStart);
	
					ByteArrayOutputStream bos = new ByteArrayOutputStream();
					byte[] out = new byte[4096];
	
					while( !inf.finished() )
					{
						int n = inf.inflate(out);
						if( n > 0 ) bos.write(out, 0, n);
						else if( inf.needsInput() )
							throw new IllegalArgumentException("truncated deflate stream");
					}
	
					pos = compressedStart + inf.getTotalIn();   // exact end of this object’s deflate

					String typeStr = null;
					switch(type)
					{
						case 1: typeStr = "commit"; break;
						case 2: typeStr = "tree"; break;
						case 3: typeStr = "blob"; break;
						case 4: typeStr = "tag"; break;
						case 6:
						case 7:
						{
							typeStr = deltaBaseObject.a;
							byte[] resolved = delta(bos.toByteArray(), deltaBaseObject.b);
							bos.reset();
							bos.write(resolved);
							break;
						}
						default: throw new IllegalArgumentException("Unsupported object type: " + type);
					}

					objects.put(startOfObject, Tuple.of(typeStr, bos.toByteArray()));
				}
				catch(Exception e)
				{
					throw new IllegalArgumentException("Failed to inflate object: " + e.getMessage(), e);
				}
			}

			List<Tuple<String, byte[]>> resolved = List.copyOf(objects.values());
			return Tuple.of(refs, resolved);
		}
		
		/**
		 * Encodes a list of Git refs status as a packfile receive response.
		 *
		 * @param refs the list of refs
		 * @param message custom success message
		 * @return a full receive response
		 */
		private static byte[] encodeReceiveResponse(Map<String, Tuple<String, String>> refs, String message)
		{
			if( message == null || message.isEmpty() ) message = "Complete.\n";
			if( !message.endsWith("\n") ) message += "\n";
			
			try( ByteArrayOutputStream out = new ByteArrayOutputStream() )
			{
				byte[] chunk = null;
				
				// ======== WRITE COMMENTS ON BAND 2
				byte[] msgBytes = message.getBytes(StandardCharsets.UTF_8);
				int offset = 0;
				while( offset < msgBytes.length )
				{
					int chunkSize = Math.min(65519, msgBytes.length - offset);
					chunk = new byte[chunkSize + 1];
					chunk[0] = 2; // Band 2 = status
					System.arraycopy(msgBytes, offset, chunk, 1, chunkSize);
					writePktLine(out, chunk);
					offset += chunkSize;
				}
				
				// =========== WRITE STATUS ON BAND 1 as a single line string that contains other pkt-lines
				try( ByteArrayOutputStream status = new ByteArrayOutputStream() )
				{
					status.write(1);
					writePktLine(status, "unpack ok");
					for( String ref : refs.keySet() )
						writePktLine(status, "ok " + ref);
					writeFlush(status);
					status.write('\n');
					
					writePktLine(out, status.toByteArray());
				}
				
				writeFlush(out);

				return out.toByteArray();
			}
			catch (IOException e)
			{
				throw new RuntimeException("Failed to encode Git receive response", e);
			}
		}
		
		/**
		 * Encodes an error response for git-receive-pack using side-band-64k (band 3).
		 *
		 * @param message the error message to send to the client
		 * @return encoded error response
		 */
		private static byte[] encodeReceiveError(String message)
		{
			if( !message.endsWith("\n") ) message += "\n";
			
			try( ByteArrayOutputStream out = new ByteArrayOutputStream() )
			{
				byte[] msgBytes = message.getBytes(StandardCharsets.UTF_8);
				int offset = 0;

				while( offset < msgBytes.length )
				{
					int chunkSize = Math.min(65519, msgBytes.length - offset);
					byte[] chunk = new byte[chunkSize + 1];
					chunk[0] = 3; // Band 3 = fatal error
					System.arraycopy(msgBytes, offset, chunk, 1, chunkSize);
					writePktLine(out, chunk);
					offset += chunkSize;
				}

				writeFlush(out);
				return out.toByteArray();
			}
			catch (IOException e)
			{
				throw new RuntimeException("Failed to encode Git error response", e);
			}
		}
		
		/**
		 * Apply deltas to the specified base object
		 * 
		 * @param deltas the input stream containing the deltas
		 * @param base the base object on which deltas should be applied
		 * @return the reconstructed file
		 */
		private static byte[] delta(byte[] deltas, byte[] base) throws IOException
		{
			int pos = 0;
			
			// first check the base size
			int baseSize = 0;
			int shift = 0;
			while (true)
			{
				int b = deltas[pos++] & 0xFF;
				baseSize |= (long)(b & 0x7F) << shift;
				if ((b & 0x80) == 0) break;
				shift += 7;
			}
			if( baseSize != base.length ) throw new IOException("Base size mismatch");
			
			// read the result size for later
			int resultSize = 0;
			shift = 0;
			while (true) {
				int b = deltas[pos++] & 0xFF;
				resultSize |= (long)(b & 0x7F) << shift;
				if ((b & 0x80) == 0) break;
				shift += 7;
			}
			
			// now apply deltas
			ByteArrayOutputStream out = new ByteArrayOutputStream();
			while( pos < deltas.length )
			{
				int opcode = deltas[pos++] & 0xFF;
				if ((opcode & 0x80) != 0)
				{
					// Copy from base
					int offset = 0, size = 0;

					if ((opcode & 0x01) != 0) offset |= (deltas[pos++] & 0xFF);
					if ((opcode & 0x02) != 0) offset |= (deltas[pos++] & 0xFF) << 8;
					if ((opcode & 0x04) != 0) offset |= (deltas[pos++] & 0xFF) << 16;
					if ((opcode & 0x08) != 0) offset |= (deltas[pos++] & 0xFF) << 24;

					if ((opcode & 0x10) != 0) size |= (deltas[pos++] & 0xFF);
					if ((opcode & 0x20) != 0) size |= (deltas[pos++] & 0xFF) << 8;
					if ((opcode & 0x40) != 0) size |= (deltas[pos++] & 0xFF) << 16;

					if (size == 0) size = 0x10000;

					if (offset + size > base.length)
						throw new IOException("Copy exceeds base length");

					out.write(base, offset, size);
				}
				else
				{
					if (pos + opcode > deltas.length)
						throw new IOException("Unexpected EOF in literal insert");

					out.write(deltas, pos, opcode);
					pos += opcode;
				}
			}
			
			// check the result size
			if( out.size() != resultSize ) throw new IOException("Result size mismatch");
			
			return out.toByteArray();
		}
	}

	/**
	 * Synchronize files and endpoints
	 */
	public static class Sync
	{
		public static final String src = "/src";
		public static final Path srcPath = Paths.get(src);
		
		/**
		 * Applies the provided changes effectively by publishing, updating or removing uniqorn endpoints.
		 * 
		 * @param changes the list of changes to apply (path, previous content, new content). 
		 * 	It may contain non-applicable file paths. 
		 * 	If a file was removed, the new content is null.
		 * 	If a file was created, the old content is null.
		 * @return the complete status message to send to the client
		 */
		public static String apply(Set<Triple<String, byte[], byte[]>> changes)
		{
			long start = System.currentTimeMillis();
			StringBuilder out =   new StringBuilder();
			StringBuilder human = new StringBuilder("---------------\n");
			
			int created = 0;
			int updated = 0;
			int deleted = 0;
			int error = 0;
			Single<Integer> ignored = Single.of(0);
			
			changes.removeIf(change ->
			{
				// file path must be "/src/[workspace name]/[file name].java"
				if( !change.a.startsWith("/src/") )
				{
					out.append("[@Uniqorn] " + Data.map().put("file", change.a).put("uri", null).put("status", "ignored").put("error", null).put("info", "Not in 'src' folder") + "\n");
					ignored.a++;
					return true;
				}
				if( !change.a.endsWith(".java") )
				{
					out.append("[@Uniqorn] " + Data.map().put("file", change.a).put("uri", null).put("status", "ignored").put("error", null).put("info", "Not a '.java' file") + "\n");
					ignored.a++;
					return true;
				}
				Path resolved = srcPath.relativize(Paths.get(change.a));
				if( resolved.getNameCount() != 2 )
				{
					out.append("[@Uniqorn] " + Data.map().put("file", change.a).put("uri", null).put("status", "ignored").put("error", null).put("info", "Not in workspace subfolder") + "\n");
					ignored.a++;
					return true;
				}
				if( !StringUtils.isComposedOf(resolved.getName(0).toString(), "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789-_.") )
				{
					out.append("[@Uniqorn] " + Data.map().put("file", change.a).put("uri", null).put("status", "ignored").put("error", null).put("info", "Invalid workspace name. Only alphanumeric and '-_.' is allowed") + "\n");
					human.append(change.a + " - Invalid workspace name. Only alphanumeric and '-_.' is allowed\n");
					ignored.a++;
					return true;
				}
				return false;
			});
			
			// first do the delete and update to keep track of the quotas
			for( Triple<String, byte[], byte[]> change : changes )
			{
				if( change.b == null ) continue; // file created
				
				GitEndpoint.Type endpoint = Registry.of(uniqorn.Endpoint.class).get((e) -> 
				{ 
					return (e instanceof GitEndpoint.Type) && e.valueOf("path").asString().equals(change.a); 
				});
				
				Path resolved = srcPath.relativize(Paths.get(change.a));
				Workspace.Type workspace = Registry.of(Workspace.class).get(resolved.getName(0).toString());
				
				String oldUrl = null;
				if( endpoint != null )
				{
					Api api = endpoint.api();
					if( api != null )
					{
						Endpoint.Type real = api.api();
						if( real != null )
						{
							oldUrl = real.method() + " " + 
								Manager.of(Config.class).get(Api.class, "prefix").asString() + 
								(workspace != null ? workspace.valueOf("prefix").asString() : "") + 
								real.url();
						}
					}
				}
				
				if( change.c == null ) // file removed
				{
					if( endpoint == null )
					{
						out.append("[@Uniqorn] " + Data.map().put("file", change.a).put("uri", null).put("status", "ignored").put("error", null).put("info", "Nothing to undeploy") + "\n");
						ignored.a++;
					}
					else
					{
						endpoint.internal(false);
						Registry.of(uniqorn.Endpoint.class).remove(endpoint);
						out.append("[@Uniqorn] " + Data.map().put("file", change.a).put("uri", oldUrl).put("status", "removed").put("error", null).put("info", null) + "\n");
						deleted++;
						if( workspace != null ) workspace.removeRelation("endpoints", endpoint);
					}
				}
				else // file updated
				{
					if( endpoint == null ) change.b = null; // mark as a create
					else
					{
						try
						{
							endpoint.updateHead();
							String newUrl = endpoint.api().api().method() + " " + 
								Manager.of(Config.class).get(Api.class, "prefix").asString() + 
								(workspace != null ? workspace.valueOf("prefix").asString() : "") + 
								endpoint.api().api().url();
							
							out.append("[@Uniqorn] " + Data.map().put("file", change.a).put("uri", newUrl).put("status", "updated").put("error", null).put("info", null) + "\n");
							updated++;
						}
						catch(Exception e)
						{
							out.append("[@Uniqorn] " + Data.map().put("file", change.a).put("uri", oldUrl).put("status", "error").put("error", e.getMessage()).put("info", "Previous version preserved") + "\n");
							human.append(change.a + " - " + Objects.requireNonNullElse(e.getMessage(), "null").replaceAll("\n", " ") + "\n");
							error++;
						}
					}
				}
			}
			
			// then process the new files
			for( Triple<String, byte[], byte[]> change : changes )
			{
				if( change.b != null ) continue; // file created
				
				// create workspace if needed
				Path resolved = srcPath.relativize(Paths.get(change.a));
				Workspace.Type workspace = Registry.of(Workspace.class).get(resolved.getName(0).toString());
				if( workspace == null )
				{
					synchronized(Workspace.class)
					{
						if( Registry.of(Workspace.class).size() >= Manager.of(Config.class).get(Api.class, "workspaces").asInt() )
						{
							out.append("[@Uniqorn] " + Data.map().put("file", change.a).put("uri", null).put("status", "error").put("error", "Maximum number of workspaces reached").put("info", "Could not create workspace " + resolved.getName(0).toString()) + "\n");
							human.append(change.a + " - Maximum number of workspaces reached\n");
							error++;
							continue;
						}
						
						workspace = Factory.of(Workspace.class).get(Workspace.class).create()
							.name(resolved.getName(0).toString())
							.parameter("prefix", "/" + resolved.getName(0).toString());
					}
				}
				
				synchronized(uniqorn.Endpoint.class)
				{
					try
					{
						if( Registry.of(uniqorn.Endpoint.class).size() >= Manager.of(Config.class).get(Api.class, "endpoints").asInt() )
							throw new Exception("Maximum number of endpoints reached");
						
						GitEndpoint.Type endpoint = Factory.of(uniqorn.Endpoint.class).get(GitEndpoint.class).create(Data.map().put("parameters", Data.map()
							.put("enabled", true)
							.put("path", change.a)
							.put("sha", "0")
							))
							.name("Git endpoint " + change.a)
							.internal(true)
							.<GitEndpoint.Type>cast();
						
						workspace.addRelation("endpoints", endpoint);
						endpoint.updateHead();
						String newUrl = endpoint.api().api().method() + " " + 
							Manager.of(Config.class).get(Api.class, "prefix").asString() + 
							(workspace != null ? workspace.valueOf("prefix").asString() : "") + 
							endpoint.api().api().url();
						
						out.append("[@Uniqorn] " + Data.map().put("file", change.a).put("uri", newUrl).put("status", "created").put("error", null).put("info", null) + "\n");
						created++;
					}
					catch(HttpException he)
					{
						if( he.code == 413 && he.data != null && he.data.isMap() && he.data.isMap("error") && !he.data.get("error").isEmpty("message") )
						{
							out.append("[@Uniqorn] " + Data.map().put("file", change.a).put("uri", null).put("status", "error").put("error", he.data.get("error").asString("message")).put("info", null) + "\n");
							human.append(change.a + " - " + he.data.get("error").asString("message").replaceAll("\n", " ") + "\n");
							error++;
						}
						else
						{
							out.append("[@Uniqorn] " + Data.map().put("file", change.a).put("uri", null).put("status", "error").put("error", he.data.asString()).put("info", null) + "\n");
							human.append(change.a + " - " + he.data.asString().replaceAll("\n", " ") + "\n");
							error++;
						}
					}
					catch(Exception e)
					{
						out.append("[@Uniqorn] " + Data.map().put("file", change.a).put("uri", null).put("status", "error").put("error", e.getMessage()).put("info", null) + "\n");
						human.append(change.a + " - " + Objects.requireNonNullElse(e.getMessage(), "null").replaceAll("\n", " ") + "\n");
						error++;
					}
				}
			}
			
			long end = System.currentTimeMillis();
			human.append("Done: created=" + created + " updated=" + updated + " removed=" + deleted + " ignored=" + ignored.a + " error=" + error + " in " + (end-start) + "ms\n");
			human.append("---------------\n");
			
			return out.append(human).toString();
		}
		
		/**
		 * Scans the git repository and checks that all workspaces and endpoints are created.
		 * Removing and adding as necessary.
		 */
		public static void resync()
		{
			List<String> all = Git.Bare.list();
			
			// first: remove endpoints
			for( uniqorn.Endpoint.Type endpoint : Registry.of(uniqorn.Endpoint.class).filter(x -> true) )
			{
				if( !(endpoint instanceof GitEndpoint.Type) ) continue;
				if( !all.contains(endpoint.valueOf("path").asString()) )
					Registry.of(uniqorn.Endpoint.class).remove(endpoint);
			}
			
			// second: remove workspaces
			for( uniqorn.Workspace.Type workspace : Registry.of(uniqorn.Workspace.class).filter(x -> true) )
			{
				if( !all.contains(src + "/" + workspace.name() + "/") )
					Registry.of(uniqorn.Workspace.class).remove(workspace);
			}
			
			// third: create workspaces
			for( String path : all )
			{
				if( !path.startsWith(src + "/") || !path.endsWith("/") ) continue;
				if( path.indexOf('/', 1) != path.lastIndexOf('/', path.length()-2) ) continue;
				
				String name = path.substring(path.indexOf('/', 1)+1, path.length()-1);
				Workspace.Type workspace = Registry.of(Workspace.class).get(name);
				if( workspace == null )
				{
					synchronized(Workspace.class)
					{
						if( !StringUtils.isComposedOf(name, "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789-_.") )
							break;
						
						if( Registry.of(Workspace.class).size() >= Manager.of(Config.class).get(Api.class, "workspaces").asInt() )
							break;
						
						workspace = Factory.of(Workspace.class).get(Workspace.class).create()
							.name(name)
							.parameter("prefix", "/" + name);
					}
				}
			}
			
			// fourth: create endpoints
			for( String path : all )
			{
				if( !path.startsWith(src + "/") || !path.endsWith(".java") ) continue;
				Path p = Paths.get(path);
				if( p.getNameCount() != 3 ) continue;
				if( Registry.of(uniqorn.Endpoint.class).get(e -> e instanceof GitEndpoint.Type && e.valueOf("path").equals(path)) != null ) continue;
				
				Workspace.Type workspace = Registry.of(Workspace.class).get(p.getName(1).toString());
				if( workspace == null ) continue; // the workspace limit was reached
				
				synchronized(uniqorn.Endpoint.class)
				{
					if( Registry.of(uniqorn.Endpoint.class).size() >= Manager.of(Config.class).get(Api.class, "endpoints").asInt() )
						break;
					
					try
					{
						GitEndpoint.Type endpoint = Factory.of(uniqorn.Endpoint.class).get(GitEndpoint.class).create(Data.map().put("parameters", Data.map()
							.put("enabled", true)
							.put("path", path)
							.put("sha", "0")
							))
							.name("Git endpoint " + path)
							.internal(true)
							.<GitEndpoint.Type>cast();
						
						workspace.addRelation("endpoints", endpoint);
						endpoint.updateHead();
					}
					catch(Exception e)
					{
						Manager.of(Logger.class).warning(uniqorn.Endpoint.class, "Recompile of {} failed with {}", path, e);
					}
				}
			}
		}
	}
}

use std::fs;
use std::os::unix::fs::MetadataExt;
use super::publish_noreplace;

#[test]
fn atomic_publication_preserves_inode_and_rejects_conflicts() {
    let dir = std::env::temp_dir().join(format!("runtime-publish-test-{}", std::process::id()));
    fs::create_dir(&dir).unwrap();
    let first = dir.join("first");
    let second = dir.join("second");
    let target = dir.join("published");
    fs::write(&first, "first").unwrap();
    fs::write(&second, "second").unwrap();
    let first_inode = fs::metadata(&first).unwrap().ino();
    let second_inode = fs::metadata(&second).unwrap().ino();

    let (first_won, second_won) = std::thread::scope(|scope| {
        let first_child = scope.spawn(|| publish_noreplace(&first, &target).unwrap());
        let second_child = scope.spawn(|| publish_noreplace(&second, &target).unwrap());
        (first_child.join().unwrap(), second_child.join().unwrap())
    });
    let result = (
        first_won,
        second_won,
        fs::read_to_string(&target).unwrap(),
        fs::metadata(&target).unwrap().ino(),
        first.exists(),
        second.exists(),
    );
    fs::remove_dir_all(&dir).unwrap();
    assert!(
        result == (true, false, "first".into(), first_inode, false, true)
            || result == (false, true, "second".into(), second_inode, true, false),
        "{result:?}"
    );
}
